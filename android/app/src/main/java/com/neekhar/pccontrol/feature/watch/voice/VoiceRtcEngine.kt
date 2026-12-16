package com.neekhar.pccontrol.feature.watch.voice

import android.content.Context
import android.media.AudioAttributes
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RTCStats
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Dedicated voice-only WebRTC engine completely separate from Cat Cams' `WebRtcRuntime`.
 *
 * Configures its own [JavaAudioDeviceModule] with `USAGE_VOICE_COMMUNICATION` +
 * `CONTENT_TYPE_SPEECH` plus hardware AEC & NS, manages a mesh of audio-only Opus
 * [PeerConnection]s (one per remote peer), buffers trickle ICE candidates until
 * `setRemoteDescription` completes, and polls `getStats` at ~5 Hz for speaking indicators.
 */
class VoiceRtcEngine(
    context: Context,
    private val onSendOffer: (peerId: String, sdp: String) -> Unit,
    private val onSendAnswer: (peerId: String, sdp: String) -> Unit,
    private val onSendIceCandidate: (peerId: String, candidate: VoiceIceCandidateDto) -> Unit,
    private val onAudioLevelsSampled: (localSpeaking: Boolean, remoteSpeakingByPeer: Map<String, Boolean>) -> Unit,
) {
    private val appContext = context.applicationContext
    private val rtcDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + rtcDispatcher)

    private var audioDeviceModule: JavaAudioDeviceModule? = null
    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var localAudioSource: AudioSource? = null
    private var localAudioTrack: AudioTrack? = null

    private data class PeerSession(
        val peerId: String,
        val pc: PeerConnection,
        var remoteDescriptionSet: Boolean = false,
        val pendingRemoteCandidates: MutableList<VoiceIceCandidateDto> = mutableListOf(),
        @Volatile var remoteAudioLevel: Double = 0.0,
    )

    private val peers = ConcurrentHashMap<String, PeerSession>()
    private var statsJob: Job? = null

    @Volatile
    private var sessionActive = false

    @Volatile
    private var foreground = true

    @Volatile
    private var muted = false

    @Volatile
    private var lastLocalSpeakActiveMs = 0L

    private val remoteLastSpeakActiveMs = ConcurrentHashMap<String, Long>()

    fun startSession(initiallyMuted: Boolean = false) {
        muted = initiallyMuted
        scope.launch {
            teardownInternal()
            val factory = createVoiceFactory()
            val constraints = MediaConstraints().apply {
                mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", "true"))
            }
            val source = factory.createAudioSource(constraints)
            val track = factory.createAudioTrack("pc-voice-local-audio", source)
            track.setEnabled(!muted)
            localAudioSource = source
            localAudioTrack = track
            sessionActive = true
            if (foreground) {
                startStatsLoopLocked()
            }
        }
    }

    /**
     * Pauses 5 Hz `getStats()` speaking-meter polling while the app is backgrounded/screen-off
     * (WebRTC audio call continues uninterrupted on native audio threads) and resumes on foreground.
     */
    fun setForeground(isForeground: Boolean) {
        if (foreground == isForeground) return
        foreground = isForeground
        scope.launch {
            if (!sessionActive) return@launch
            if (foreground) {
                startStatsLoopLocked()
            } else {
                statsJob?.cancel()
                statsJob = null
            }
        }
    }

    fun setMuted(isMuted: Boolean) {
        muted = isMuted
        scope.launch {
            runCatching { localAudioTrack?.setEnabled(!isMuted) }
            if (isMuted) {
                lastLocalSpeakActiveMs = 0L
            }
        }
    }

    fun ensurePeer(peerId: String, initiateOffer: Boolean) {
        val cleanId = peerId.trim()
        if (cleanId.isEmpty()) return
        scope.launch {
            if (!sessionActive) return@launch
            val existing = peers[cleanId]
            if (existing != null) {
                if (initiateOffer && existing.pc.signalingState() == PeerConnection.SignalingState.STABLE &&
                    existing.pc.localDescription == null
                ) {
                    createAndSendOfferLocked(existing)
                }
                return@launch
            }
            val session = createPeerSessionLocked(cleanId) ?: return@launch
            if (initiateOffer) {
                createAndSendOfferLocked(session)
            }
        }
    }

    fun handleRemoteOffer(fromPeerId: String, sdp: String) {
        val cleanId = fromPeerId.trim()
        if (cleanId.isEmpty() || sdp.isBlank()) return
        scope.launch {
            if (!sessionActive) return@launch
            val session = peers[cleanId] ?: createPeerSessionLocked(cleanId) ?: return@launch
            val remoteDesc = SessionDescription(SessionDescription.Type.OFFER, sdp)
            session.pc.setRemoteDescription(
                simpleSdpObserver(
                    onSet = {
                        scope.launch {
                            if (!sessionActive || peers[cleanId] !== session) return@launch
                            session.remoteDescriptionSet = true
                            flushPendingCandidatesLocked(session)
                            createAndSendAnswerLocked(session)
                        }
                    },
                    onFailed = { err ->
                        Log.w(TAG, "setRemoteDescription(OFFER) failed for $cleanId: $err")
                    },
                ),
                remoteDesc,
            )
        }
    }

    fun handleRemoteAnswer(fromPeerId: String, sdp: String) {
        val cleanId = fromPeerId.trim()
        if (cleanId.isEmpty() || sdp.isBlank()) return
        scope.launch {
            if (!sessionActive) return@launch
            val session = peers[cleanId] ?: return@launch
            val remoteDesc = SessionDescription(SessionDescription.Type.ANSWER, sdp)
            session.pc.setRemoteDescription(
                simpleSdpObserver(
                    onSet = {
                        scope.launch {
                            if (!sessionActive || peers[cleanId] !== session) return@launch
                            session.remoteDescriptionSet = true
                            flushPendingCandidatesLocked(session)
                        }
                    },
                    onFailed = { err ->
                        Log.w(TAG, "setRemoteDescription(ANSWER) failed for $cleanId: $err")
                    },
                ),
                remoteDesc,
            )
        }
    }

    fun handleRemoteIceCandidate(fromPeerId: String, candidate: VoiceIceCandidateDto) {
        val cleanId = fromPeerId.trim()
        if (cleanId.isEmpty() || candidate.candidate.isBlank()) return
        scope.launch {
            if (!sessionActive) return@launch
            val session = peers[cleanId] ?: createPeerSessionLocked(cleanId) ?: return@launch
            if (session.remoteDescriptionSet) {
                addIceCandidateLocked(session, candidate)
            } else {
                session.pendingRemoteCandidates.add(candidate)
            }
        }
    }

    fun removePeer(peerId: String) {
        val cleanId = peerId.trim()
        if (cleanId.isEmpty()) return
        scope.launch {
            closePeerLocked(cleanId)
        }
    }

    fun resetPeers() {
        scope.launch {
            val ids = peers.keys.toList()
            ids.forEach { closePeerLocked(it) }
            remoteLastSpeakActiveMs.clear()
        }
    }

    fun stopSession() {
        sessionActive = false
        scope.launch {
            teardownInternal()
        }
    }

    private fun createVoiceFactory(): PeerConnectionFactory {
        if (nativeInitialized.compareAndSet(false, true)) {
            val initOpts = PeerConnectionFactory.InitializationOptions.builder(appContext)
                .createInitializationOptions()
            PeerConnectionFactory.initialize(initOpts)
        }

        val adm = JavaAudioDeviceModule.builder(appContext)
            .setEnableVolumeLogger(false)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .apply {
                if (JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported()) {
                    setUseHardwareAcousticEchoCanceler(true)
                }
                if (JavaAudioDeviceModule.isBuiltInNoiseSuppressorSupported()) {
                    setUseHardwareNoiseSuppressor(true)
                }
            }
            .createAudioDeviceModule()
        audioDeviceModule = adm

        return PeerConnectionFactory.builder()
            .setAudioDeviceModule(adm)
            .createPeerConnectionFactory()
            .also { peerConnectionFactory = it }
    }

    private fun createPeerSessionLocked(peerId: String): PeerSession? {
        val factory = peerConnectionFactory ?: return null
        val iceServers = listOf(
            PeerConnection.IceServer.builder(STUN_SERVER_URL).createIceServer(),
        )
        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
        }

        val pc = factory.createPeerConnection(
            rtcConfig,
            object : PeerConnection.Observer {
                override fun onSignalingChange(newState: PeerConnection.SignalingState?) = Unit
                override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) = Unit
                override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
                override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState?) = Unit
                override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit
                override fun onAddStream(stream: MediaStream?) = Unit
                override fun onRemoveStream(stream: MediaStream?) = Unit
                override fun onDataChannel(dc: DataChannel?) = Unit
                override fun onRenegotiationNeeded() = Unit

                override fun onIceCandidate(candidate: IceCandidate?) {
                    if (!sessionActive || candidate == null || candidate.sdp.isBlank()) return
                    onSendIceCandidate(
                        peerId,
                        VoiceIceCandidateDto(
                            candidate = candidate.sdp,
                            sdpMid = candidate.sdpMid,
                            sdpMLineIndex = candidate.sdpMLineIndex,
                        ),
                    )
                }

                override fun onTrack(transceiver: RtpTransceiver?) {
                    val track = transceiver?.receiver?.track() as? AudioTrack ?: return
                    runCatching { track.setEnabled(true) }
                }

                override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
                    val track = receiver?.track() as? AudioTrack ?: return
                    runCatching { track.setEnabled(true) }
                }

                override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
                    Log.d(TAG, "Peer $peerId connection state: $newState")
                }
            },
        ) ?: return null

        val track = localAudioTrack
        if (track != null) {
            runCatching { pc.addTrack(track, listOf(LOCAL_STREAM_ID)) }
                .onFailure { Log.w(TAG, "addTrack failed for $peerId", it) }
        }

        val session = PeerSession(peerId = peerId, pc = pc)
        peers[peerId] = session
        return session
    }

    private fun createAndSendOfferLocked(session: PeerSession) {
        session.pc.createOffer(
            simpleSdpObserver(
                onCreated = { sdp ->
                    scope.launch {
                        if (!sessionActive || peers[session.peerId] !== session) return@launch
                        session.pc.setLocalDescription(
                            simpleSdpObserver(
                                onSet = {
                                    if (sessionActive && peers[session.peerId] === session) {
                                        onSendOffer(session.peerId, sdp.description)
                                    }
                                },
                                onFailed = { err ->
                                    Log.w(TAG, "setLocalDescription(OFFER) failed for ${session.peerId}: $err")
                                },
                            ),
                            sdp,
                        )
                    }
                },
                onFailed = { err ->
                    Log.w(TAG, "createOffer failed for ${session.peerId}: $err")
                },
            ),
            audioOnlySdpConstraints(),
        )
    }

    private fun createAndSendAnswerLocked(session: PeerSession) {
        session.pc.createAnswer(
            simpleSdpObserver(
                onCreated = { sdp ->
                    scope.launch {
                        if (!sessionActive || peers[session.peerId] !== session) return@launch
                        session.pc.setLocalDescription(
                            simpleSdpObserver(
                                onSet = {
                                    if (sessionActive && peers[session.peerId] === session) {
                                        onSendAnswer(session.peerId, sdp.description)
                                    }
                                },
                                onFailed = { err ->
                                    Log.w(TAG, "setLocalDescription(ANSWER) failed for ${session.peerId}: $err")
                                },
                            ),
                            sdp,
                        )
                    }
                },
                onFailed = { err ->
                    Log.w(TAG, "createAnswer failed for ${session.peerId}: $err")
                },
            ),
            audioOnlySdpConstraints(),
        )
    }

    private fun flushPendingCandidatesLocked(session: PeerSession) {
        if (session.pendingRemoteCandidates.isEmpty()) return
        val queued = session.pendingRemoteCandidates.toList()
        session.pendingRemoteCandidates.clear()
        queued.forEach { addIceCandidateLocked(session, it) }
    }

    private fun addIceCandidateLocked(session: PeerSession, dto: VoiceIceCandidateDto) {
        val mid = dto.sdpMid ?: "0"
        val mLine = dto.sdpMLineIndex ?: 0
        runCatching {
            session.pc.addIceCandidate(IceCandidate(mid, mLine, dto.candidate))
        }.onFailure { Log.w(TAG, "addIceCandidate failed for ${session.peerId}", it) }
    }

    private fun closePeerLocked(peerId: String) {
        remoteLastSpeakActiveMs.remove(peerId)
        val removed = peers.remove(peerId) ?: return
        removed.pendingRemoteCandidates.clear()
        runCatching { removed.pc.close() }
        runCatching { removed.pc.dispose() }
    }

    private fun startStatsLoopLocked() {
        statsJob?.cancel()
        if (!foreground) {
            statsJob = null
            return
        }
        statsJob = scope.launch {
            while (isActive && sessionActive && foreground) {
                delay(STATS_POLL_INTERVAL_MS)
                if (!sessionActive || !foreground) break
                sampleAudioLevelsLocked()
            }
        }
    }

    private fun sampleAudioLevelsLocked() {
        val snapshot = peers.values.toList()
        if (snapshot.isEmpty()) {
            if (!muted) {
                val now = System.currentTimeMillis()
                val localSpeaking = (now - lastLocalSpeakActiveMs) < SPEAK_HOLD_MS
                onAudioLevelsSampled(localSpeaking, emptyMap())
            } else {
                onAudioLevelsSampled(false, emptyMap())
            }
            return
        }

        val now = System.currentTimeMillis()
        snapshot.forEach { session ->
            runCatching {
                session.pc.getStats { report ->
                    if (!sessionActive) return@getStats
                    val (localLvl, remoteLvl) = extractAudioLevels(report.statsMap.values)
                    val sampleNow = System.currentTimeMillis()
                    if (!muted && localLvl >= LOCAL_SPEAK_THRESHOLD) {
                        lastLocalSpeakActiveMs = sampleNow
                    }
                    session.remoteAudioLevel = remoteLvl
                    if (remoteLvl >= REMOTE_SPEAK_THRESHOLD) {
                        remoteLastSpeakActiveMs[session.peerId] = sampleNow
                    }
                }
            }
        }

        val localSpeaking = !muted && (now - lastLocalSpeakActiveMs) < SPEAK_HOLD_MS
        val remoteSpeaking = buildMap {
            for (s in snapshot) {
                val lastMs = remoteLastSpeakActiveMs[s.peerId] ?: 0L
                put(s.peerId, (now - lastMs) < SPEAK_HOLD_MS)
            }
        }
        onAudioLevelsSampled(localSpeaking, remoteSpeaking)
    }

    private fun extractAudioLevels(stats: Collection<RTCStats>): Pair<Double, Double> {
        var localLevel = 0.0
        var remoteLevel = 0.0
        for (stat in stats) {
            val m = stat.members
            when (stat.type) {
                "media-source" -> {
                    val kind = (m["kind"] ?: m["mediaType"]) as? String
                    if (kind == "audio") {
                        val lvl = (m["audioLevel"] as? Number)?.toDouble() ?: 0.0
                        if (lvl > localLevel) localLevel = lvl
                    }
                }
                "inbound-rtp" -> {
                    val kind = (m["kind"] ?: m["mediaType"]) as? String
                    if (kind == "audio") {
                        val lvl = (m["audioLevel"] as? Number)?.toDouble() ?: 0.0
                        if (lvl > remoteLevel) remoteLevel = lvl
                    }
                }
                "track" -> {
                    val kind = (m["kind"] ?: m["mediaType"]) as? String
                    if (kind == "audio") {
                        val lvl = (m["audioLevel"] as? Number)?.toDouble() ?: 0.0
                        val isRemote = (m["remoteSource"] as? Boolean) == true
                        if (isRemote) {
                            if (lvl > remoteLevel) remoteLevel = lvl
                        } else {
                            if (lvl > localLevel) localLevel = lvl
                        }
                    }
                }
            }
        }
        return localLevel to remoteLevel
    }

    private fun teardownInternal() {
        sessionActive = false
        statsJob?.cancel()
        statsJob = null
        lastLocalSpeakActiveMs = 0L
        remoteLastSpeakActiveMs.clear()

        val ids = peers.keys.toList()
        ids.forEach { closePeerLocked(it) }

        val track = localAudioTrack
        localAudioTrack = null
        runCatching {
            track?.setEnabled(false)
            track?.dispose()
        }

        val source = localAudioSource
        localAudioSource = null
        runCatching { source?.dispose() }

        val factory = peerConnectionFactory
        peerConnectionFactory = null
        runCatching { factory?.dispose() }

        val adm = audioDeviceModule
        audioDeviceModule = null
        runCatching { adm?.release() }
    }

    private fun audioOnlySdpConstraints(): MediaConstraints = MediaConstraints().apply {
        mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
        mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
    }

    private fun simpleSdpObserver(
        onCreated: ((SessionDescription) -> Unit)? = null,
        onSet: (() -> Unit)? = null,
        onFailed: (String) -> Unit,
    ): SdpObserver = object : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription?) {
            if (sdp != null) onCreated?.invoke(sdp) else onFailed("null SDP")
        }

        override fun onSetSuccess() {
            onSet?.invoke()
        }

        override fun onCreateFailure(error: String?) {
            onFailed(error ?: "SDP create failed")
        }

        override fun onSetFailure(error: String?) {
            onFailed(error ?: "SDP set failed")
        }
    }

    companion object {
        private const val TAG = "VoiceRtcEngine"
        private const val STUN_SERVER_URL = "stun:stun.l.google.com:19302"
        private const val LOCAL_STREAM_ID = "pc-voice-stream"
        private const val STATS_POLL_INTERVAL_MS = 200L // ~5 Hz audio level sampling
        private const val LOCAL_SPEAK_THRESHOLD = 0.03
        private const val REMOTE_SPEAK_THRESHOLD = 0.025
        private const val SPEAK_HOLD_MS = 450L

        private val nativeInitialized = AtomicBoolean(false)
    }
}
