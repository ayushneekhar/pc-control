package com.neekhar.pccontrol.feature.watch.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.neekhar.pccontrol.core.network.ApiResult
import com.neekhar.pccontrol.core.storage.AppPrefs
import com.neekhar.pccontrol.feature.watch.player.WatchPlayerRepository
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayHelpers
import com.neekhar.pccontrol.feature.watch.syncplay.VoicePeerInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Application-scoped manager coordinating Watch Together WebRTC voice chat:
 * - Bootstraps a Jellyfin SyncPlay session token & voice signaling URL via `pc-api`.
 * - Connects signaling WebSocket (`/api/voice/ws?roomId=...&token=...&deviceName=...`) with
 *   keepalive pings and reconnect backoff.
 * - Coordinates [VoiceRtcEngine] (dedicated `USAGE_VOICE_COMMUNICATION` audio-only Opus mesh),
 *   [VoiceAudioRouter] (Bluetooth / Headset / Speaker / Earpiece), and [VoiceChatService]
 *   (microphone foreground service so the call survives screen lock & background navigation).
 */
class VoiceChatManager(
    context: Context,
    private val watchPlayerRepository: WatchPlayerRepository,
    baseOkHttpClient: OkHttpClient,
    private val prefs: AppPrefs,
    private val appScope: CoroutineScope,
) {
    private val appContext = context.applicationContext

    private val wsClient: OkHttpClient = baseOkHttpClient.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val _state = MutableStateFlow(VoiceCallUiState())
    val state: StateFlow<VoiceCallUiState> = _state.asStateFlow()

    private val audioRouter = VoiceAudioRouter(
        context = appContext,
        onRoutesChanged = { active, available ->
            _state.update { it.copy(activeRoute = active, availableRoutes = available) }
        },
    )

    private val rtcEngine = VoiceRtcEngine(
        context = appContext,
        onSendOffer = { peerId, sdp ->
            sendWs(VoiceProtocol.encodeOfferMessage(toPeerId = peerId, sdp = sdp))
        },
        onSendAnswer = { peerId, sdp ->
            sendWs(VoiceProtocol.encodeAnswerMessage(toPeerId = peerId, sdp = sdp))
        },
        onSendIceCandidate = { peerId, candidate ->
            sendWs(VoiceProtocol.encodeIceCandidateMessage(toPeerId = peerId, candidate = candidate))
        },
        onAudioLevelsSampled = { localSpeaking, remoteSpeakingByPeer ->
            handleAudioLevels(localSpeaking, remoteSpeakingByPeer)
        },
    )

    private val wsLock = Any()
    private val sessionGen = AtomicInteger(0)

    @Volatile
    private var activeWebSocket: WebSocket? = null
    private var runnerJob: Job? = null
    private var pingJob: Job? = null

    @Volatile
    private var lastSentMuted: Boolean? = null

    @Volatile
    private var lastSentSpeaking: Boolean? = null

    private val serverSpeakingByPeer = ConcurrentHashMap<String, Boolean>()

    fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun joinRoom(roomId: String, roomName: String? = null) {
        val cleanRoomId = roomId.trim()
        if (cleanRoomId.isEmpty()) return

        if (!hasMicPermission()) {
            _state.update {
                it.copy(
                    connectionState = VoiceConnectionState.ERROR,
                    error = "Microphone permission is required for voice chat.",
                )
            }
            return
        }

        val current = _state.value
        if (current.isInRoom(cleanRoomId)) {
            return
        }

        val myGen = sessionGen.incrementAndGet()
        cancelJobsAndCloseWs()

        val displayRoom = roomName?.trim()?.takeIf { it.isNotEmpty() } ?: "SyncPlay room"
        lastSentMuted = null
        lastSentSpeaking = null
        serverSpeakingByPeer.clear()

        _state.update {
            it.copy(
                connectionState = VoiceConnectionState.CONNECTING,
                roomId = cleanRoomId,
                roomName = displayRoom,
                myPeerId = null,
                peers = emptyList(),
                isMuted = false,
                isLocalSpeaking = false,
                error = null,
                connectedSinceMs = null,
            )
        }

        VoiceChatService.start(appContext)
        audioRouter.activate()
        rtcEngine.startSession(initiallyMuted = false)

        runnerJob = appScope.launch(Dispatchers.IO) {
            runVoiceSessionLoop(
                myGen = myGen,
                roomId = cleanRoomId,
                roomName = displayRoom,
            )
        }
    }

    fun leaveRoom() {
        sessionGen.incrementAndGet()
        cancelJobsAndCloseWs()
        rtcEngine.stopSession()
        audioRouter.deactivate()
        lastSentMuted = null
        lastSentSpeaking = null
        serverSpeakingByPeer.clear()
        _state.update {
            VoiceCallUiState(
                activeRoute = it.activeRoute,
                availableRoutes = it.availableRoutes,
            )
        }
        VoiceChatService.stop(appContext)
    }

    fun toggleMute() {
        setMuted(!_state.value.isMuted)
    }

    fun setMuted(muted: Boolean) {
        if (!_state.value.isActive) return
        rtcEngine.setMuted(muted)
        _state.update { cur ->
            cur.copy(
                isMuted = muted,
                isLocalSpeaking = if (muted) false else cur.isLocalSpeaking,
            )
        }
        pushLocalStateOverWs(muted = muted, speaking = if (muted) false else _state.value.isLocalSpeaking)
    }

    fun cycleAudioRoute() {
        audioRouter.cycleRoute()
    }

    fun setAudioRoute(route: VoiceAudioRoute) {
        audioRouter.setRoute(route)
    }

    fun clearError() {
        _state.update { cur ->
            if (cur.connectionState == VoiceConnectionState.ERROR) {
                cur.copy(connectionState = VoiceConnectionState.IDLE, error = null)
            } else {
                cur.copy(error = null)
            }
        }
    }

    private suspend fun runVoiceSessionLoop(
        myGen: Int,
        roomId: String,
        roomName: String,
    ) {
        val deviceName = defaultDeviceName()
        val deviceId = buildVoiceDeviceId()

        var forceRefreshToken = false
        var backoffMs = INITIAL_BACKOFF_MS
        var hadConnected = false

        while (appScope.isActive && sessionGen.get() == myGen) {
            val sessRes = watchPlayerRepository.bootstrapSyncPlaySession(
                deviceId = deviceId,
                deviceName = deviceName,
                forceRefresh = forceRefreshToken,
            )
            if (sessionGen.get() != myGen) break

            val sess = when (sessRes) {
                is ApiResult.Success -> sessRes.data
                is ApiResult.Error -> {
                    val msg = if (sessRes.statusCode == 0) {
                        "Connect to Tailscale to join voice chat."
                    } else {
                        sessRes.message.ifBlank { "Could not bootstrap voice session." }
                    }
                    if (!hadConnected) {
                        failSession(myGen, msg)
                        return
                    }
                    _state.update {
                        if (sessionGen.get() == myGen) {
                            it.copy(connectionState = VoiceConnectionState.RECONNECTING, error = msg)
                        } else {
                            it
                        }
                    }
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2L).coerceAtMost(MAX_BACKOFF_MS)
                    continue
                }
            }
            forceRefreshToken = false

            val baseSignalingUrl = SyncPlayHelpers.deriveVoiceSignalingUrl(
                jellyfinUrl = sess.jellyfinUrl,
                explicitVoiceUrl = sess.voiceSignalingUrl,
            )
            if (baseSignalingUrl.isBlank() || sess.accessToken.isBlank()) {
                failSession(myGen, "Voice signaling URL unavailable.")
                return
            }

            _state.update {
                if (sessionGen.get() == myGen) {
                    it.copy(selfUserName = sess.userName.ifBlank { "ayush" })
                } else {
                    it
                }
            }

            val wsUrl = VoiceProtocol.buildSignalingWebSocketUrl(
                baseSignalingUrl = baseSignalingUrl,
                roomId = roomId,
                token = sess.accessToken,
                deviceName = deviceName,
            )

            val closedSignal = CompletableDeferred<Pair<Int?, String?>>()
            val req = Request.Builder().url(wsUrl).build()
            val listener = object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (sessionGen.get() != myGen) {
                        runCatching { webSocket.close(1000, "stale") }
                        return
                    }
                    backoffMs = INITIAL_BACKOFF_MS
                    startPingLoop(myGen, webSocket)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (sessionGen.get() != myGen) return
                    val msg = VoiceProtocol.parseServerMessage(text) ?: return
                    if (msg is VoiceServerMessage.Welcome) {
                        hadConnected = true
                    }
                    handleServerMessage(myGen, msg)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    runCatching { webSocket.close(1000, null) }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    stopPingLoop()
                    closedSignal.complete(code to reason.ifBlank { "Closed ($code)" })
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    stopPingLoop()
                    val code = response?.code
                    val reason = t.message ?: response?.let { "HTTP ${it.code}" } ?: "Voice connection failed"
                    closedSignal.complete(code to reason)
                }
            }

            val ws = wsClient.newWebSocket(req, listener)
            synchronized(wsLock) {
                if (sessionGen.get() != myGen) {
                    runCatching { ws.close(1000, "stale") }
                    return
                }
                activeWebSocket = ws
            }

            val (closeCode, closeReason) = try {
                closedSignal.await()
            } catch (e: CancellationException) {
                runCatching { ws.close(1000, "cancelled") }
                throw e
            } finally {
                stopPingLoop()
                synchronized(wsLock) {
                    if (activeWebSocket === ws) activeWebSocket = null
                }
            }

            if (sessionGen.get() != myGen) break

            // Auth failure -> refresh Jellyfin token once before giving up
            if (closeCode == 401 || closeCode == 403 || closeCode == 4401) {
                forceRefreshToken = true
            }

            rtcEngine.resetPeers()
            _state.update {
                if (sessionGen.get() == myGen) {
                    it.copy(
                        connectionState = VoiceConnectionState.RECONNECTING,
                        peers = emptyList(),
                        myPeerId = null,
                        error = closeReason,
                    )
                } else {
                    it
                }
            }

            delay(backoffMs)
            backoffMs = (backoffMs * 2L).coerceAtMost(MAX_BACKOFF_MS)
        }
    }

    private fun handleServerMessage(myGen: Int, msg: VoiceServerMessage) {
        if (sessionGen.get() != myGen) return
        when (msg) {
            is VoiceServerMessage.Welcome -> {
                val remotePeers = msg.peers.filter { it.peerId != msg.peerId }
                serverSpeakingByPeer.clear()
                remotePeers.forEach { serverSpeakingByPeer[it.peerId] = it.speaking }
                _state.update { cur ->
                    if (sessionGen.get() != myGen) return@update cur
                    cur.copy(
                        connectionState = VoiceConnectionState.CONNECTED,
                        roomId = msg.roomId,
                        myPeerId = msg.peerId,
                        peers = remotePeers,
                        error = null,
                        connectedSinceMs = cur.connectedSinceMs ?: System.currentTimeMillis(),
                    )
                }
                val curState = _state.value
                lastSentMuted = null
                lastSentSpeaking = null
                pushLocalStateOverWs(muted = curState.isMuted, speaking = false)

                remotePeers.forEach { remote ->
                    val shouldOffer = VoiceProtocol.shouldInitiateOffer(msg.peerId, remote.peerId)
                    rtcEngine.ensurePeer(remote.peerId, initiateOffer = shouldOffer)
                }
            }

            is VoiceServerMessage.PeerJoined -> {
                val myId = _state.value.myPeerId
                if (msg.peer.peerId == myId) return
                serverSpeakingByPeer[msg.peer.peerId] = msg.peer.speaking
                _state.update { cur ->
                    if (sessionGen.get() != myGen) return@update cur
                    val updated = cur.peers.filterNot { it.peerId == msg.peer.peerId } + msg.peer
                    cur.copy(peers = updated)
                }
                if (!myId.isNullOrBlank()) {
                    val shouldOffer = VoiceProtocol.shouldInitiateOffer(myId, msg.peer.peerId)
                    rtcEngine.ensurePeer(msg.peer.peerId, initiateOffer = shouldOffer)
                }
            }

            is VoiceServerMessage.PeerLeft -> {
                serverSpeakingByPeer.remove(msg.peerId)
                rtcEngine.removePeer(msg.peerId)
                _state.update { cur ->
                    if (sessionGen.get() != myGen) return@update cur
                    cur.copy(peers = cur.peers.filterNot { it.peerId == msg.peerId })
                }
            }

            is VoiceServerMessage.PeerState -> {
                serverSpeakingByPeer[msg.peerId] = msg.speaking && !msg.muted
                _state.update { cur ->
                    if (sessionGen.get() != myGen) return@update cur
                    cur.copy(
                        peers = cur.peers.map { peer ->
                            if (peer.peerId == msg.peerId) {
                                peer.copy(muted = msg.muted, speaking = msg.speaking && !msg.muted)
                            } else {
                                peer
                            }
                        },
                    )
                }
            }

            is VoiceServerMessage.Signal -> {
                when (msg.signalType) {
                    VoiceSignalType.OFFER -> {
                        val sdp = msg.sdp ?: return
                        rtcEngine.handleRemoteOffer(msg.fromPeerId, sdp)
                    }
                    VoiceSignalType.ANSWER -> {
                        val sdp = msg.sdp ?: return
                        rtcEngine.handleRemoteAnswer(msg.fromPeerId, sdp)
                    }
                    VoiceSignalType.ICE_CANDIDATE -> {
                        val cand = msg.candidate ?: return
                        rtcEngine.handleRemoteIceCandidate(msg.fromPeerId, cand)
                    }
                }
            }

            is VoiceServerMessage.Error -> {
                Log.w(TAG, "Voice server error: ${msg.message}")
                _state.update { cur ->
                    if (sessionGen.get() == myGen) cur.copy(error = msg.message) else cur
                }
            }

            VoiceServerMessage.Pong -> Unit
        }
    }

    private fun handleAudioLevels(
        localSpeaking: Boolean,
        remoteSpeakingByPeer: Map<String, Boolean>,
    ) {
        val cur = _state.value
        if (!cur.isActive) return
        val effLocalSpeaking = if (cur.isMuted) false else localSpeaking

        val remoteChanged = remoteSpeakingByPeer.any { (peerId, sampled) ->
            val peer = cur.peers.firstOrNull { it.peerId == peerId }
            val combined = sampled || (serverSpeakingByPeer[peerId] == true)
            peer != null && !peer.muted && peer.speaking != combined
        }

        if (effLocalSpeaking != cur.isLocalSpeaking || remoteChanged) {
            _state.update { st ->
                if (!st.isActive) return@update st
                st.copy(
                    isLocalSpeaking = if (st.isMuted) false else effLocalSpeaking,
                    peers = if (remoteSpeakingByPeer.isEmpty()) {
                        st.peers
                    } else {
                        st.peers.map { p ->
                            val sampled = remoteSpeakingByPeer[p.peerId]
                            if (sampled != null && !p.muted) {
                                val combined = sampled || (serverSpeakingByPeer[p.peerId] == true)
                                p.copy(speaking = combined)
                            } else {
                                p
                            }
                        }
                    },
                )
            }
        }

        if (cur.connectionState == VoiceConnectionState.CONNECTED) {
            pushLocalStateOverWs(muted = cur.isMuted, speaking = effLocalSpeaking)
        }
    }

    private fun pushLocalStateOverWs(muted: Boolean, speaking: Boolean) {
        if (lastSentMuted == muted && lastSentSpeaking == speaking) return
        lastSentMuted = muted
        lastSentSpeaking = speaking
        sendWs(VoiceProtocol.encodeStateMessage(muted = muted, speaking = speaking))
    }

    private fun sendWs(payload: String) {
        val ws = synchronized(wsLock) { activeWebSocket }
        if (ws != null) {
            runCatching { ws.send(payload) }
        }
    }

    private fun startPingLoop(myGen: Int, ws: WebSocket) {
        stopPingLoop()
        pingJob = appScope.launch(Dispatchers.IO) {
            while (isActive && sessionGen.get() == myGen) {
                delay(WS_PING_INTERVAL_MS)
                if (sessionGen.get() != myGen) break
                val currentWs = synchronized(wsLock) { activeWebSocket }
                if (currentWs !== ws) break
                runCatching { ws.send(VoiceProtocol.encodePingMessage()) }
            }
        }
    }

    private fun stopPingLoop() {
        pingJob?.cancel()
        pingJob = null
    }

    private fun cancelJobsAndCloseWs() {
        stopPingLoop()
        runnerJob?.cancel()
        runnerJob = null
        val ws = synchronized(wsLock) {
            val prev = activeWebSocket
            activeWebSocket = null
            prev
        }
        runCatching { ws?.close(1000, "client closing") }
    }

    private fun failSession(myGen: Int, message: String) {
        if (sessionGen.get() != myGen) return
        cancelJobsAndCloseWs()
        rtcEngine.stopSession()
        audioRouter.deactivate()
        VoiceChatService.stop(appContext)
        _state.update {
            VoiceCallUiState(
                connectionState = VoiceConnectionState.ERROR,
                error = message,
                activeRoute = it.activeRoute,
                availableRoutes = it.availableRoutes,
            )
        }
    }

    private fun defaultDeviceName(): String {
        val model = runCatching { Build.MODEL?.trim() }.getOrNull().orEmpty()
        return model.ifBlank { "PC Control Android" }
    }

    private fun buildVoiceDeviceId(): String {
        val fp = prefs.current.value.deviceFingerprint?.trim().orEmpty()
            .replace(Regex("[^0-9a-zA-Z._:-]"), "")
            .take(24)
        return if (fp.length >= 4) "pcc-voice-$fp" else "pcc-voice-android"
    }

    companion object {
        private const val TAG = "VoiceChatManager"
        private const val WS_PING_INTERVAL_MS = 20_000L
        private const val INITIAL_BACKOFF_MS = 1_500L
        private const val MAX_BACKOFF_MS = 15_000L
    }
}
