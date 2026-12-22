package com.neekhar.pccontrol.feature.watch.voice

import android.os.Build
import com.neekhar.pccontrol.core.network.ApiResult
import com.neekhar.pccontrol.core.storage.AppPrefs
import com.neekhar.pccontrol.feature.watch.player.WatchPlayerRepository
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayHelpers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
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
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class RoomChannelBootstrap(
    val roomChannelBaseUrl: String,
    val accessToken: String,
    val userName: String,
    val deviceName: String,
    val clientId: String,
)

interface RoomChannelTransport {
    fun send(text: String): Boolean
    fun close(code: Int, reason: String? = null)
}

interface RoomChannelTransportCallbacks {
    fun onOpen()
    fun onMessage(text: String)
    fun onClosed(code: Int?, reason: String?)
}

fun interface RoomChannelTransportFactory {
    fun connect(url: String, callbacks: RoomChannelTransportCallbacks): RoomChannelTransport
}

/**
 * Production OkHttp WebSocket transport for `/api/room/ws` with 25s RFC6455 keepalive pings.
 */
class OkHttpRoomChannelTransportFactory(
    baseOkHttpClient: OkHttpClient,
) : RoomChannelTransportFactory {
    private val wsClient: OkHttpClient = baseOkHttpClient.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    override fun connect(url: String, callbacks: RoomChannelTransportCallbacks): RoomChannelTransport {
        val req = Request.Builder().url(url).build()
        val ws = wsClient.newWebSocket(
            req,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    callbacks.onOpen()
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    callbacks.onMessage(text)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    runCatching { webSocket.close(1000, null) }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    callbacks.onClosed(code, reason.ifBlank { "Closed ($code)" })
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val code = response?.code
                    val reason = t.message ?: response?.let { "HTTP ${it.code}" } ?: "Room channel failed"
                    callbacks.onClosed(code, reason)
                }
            },
        )
        return object : RoomChannelTransport {
            override fun send(text: String): Boolean = runCatching { ws.send(text) }.getOrDefault(false)
            override fun close(code: Int, reason: String?) {
                runCatching { ws.close(code, reason) }
            }
        }
    }
}

/**
 * Mic-free Watch Together Room Chat & Quick Reactions channel manager (`/api/room/ws`).
 *
 * Shared across `TvRemoteScreen` and `WatchPlayerScreen` via [setRoomSource]:
 * - Connects automatically whenever an active SyncPlay group exists (`phone_player` takes
 *   precedence over `tv_remote`).
 * - Exponential backoff reconnect on network drops; refreshes Jellyfin token on 401/403.
 * - Cleanly disconnects and resets room history when leaving or switching SyncPlay rooms.
 * - Deduplicates outgoing/incoming messages via `clientId`, `clientMsgId`, and server `id`.
 * - Tracks unread message count and transient partner preview pills while the chat sheet is closed.
 */
class RoomChatManager(
    private val scope: CoroutineScope,
    private val bootstrapProvider: suspend (forceRefresh: Boolean) -> ApiResult<RoomChannelBootstrap>,
    private val transportFactory: RoomChannelTransportFactory,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val reconnectDelaysMs: List<Long> = DEFAULT_RECONNECT_DELAYS_MS,
    private val pingIntervalMs: Long = DEFAULT_PING_INTERVAL_MS,
    private val ackTimeoutMs: Long = DEFAULT_ACK_TIMEOUT_MS,
    private val previewDurationMs: Long = DEFAULT_PREVIEW_DURATION_MS,
    private val nowIsoProvider: () -> String = { Instant.now().toString() },
    private val clientMsgIdGenerator: () -> String = { RoomChatProtocol.generateClientMsgId() },
) {
    private val _state = MutableStateFlow(RoomChatUiState())
    val state: StateFlow<RoomChatUiState> = _state.asStateFlow()

    private val sourceLock = Any()
    private val roomSources = LinkedHashMap<String, Pair<String, String?>>()

    private val transportLock = Any()
    private val sessionGen = AtomicInteger(0)
    private val eventSeq = AtomicLong(0L)

    @Volatile
    private var activeTransport: RoomChannelTransport? = null
    private var runnerJob: Job? = null
    private var pingJob: Job? = null
    private var previewClearJob: Job? = null

    private val ackTimers = ConcurrentHashMap<String, Job>()
    private val sentClientMsgIds = ConcurrentHashMap.newKeySet<String>()

    /**
     * Registers or clears an active SyncPlay room from a UI source (e.g. [SOURCE_TV_REMOTE]
     * or [SOURCE_PHONE_PLAYER]). Phone player takes precedence if both are set.
     */
    fun setRoomSource(
        sourceKey: String,
        roomId: String?,
        roomName: String? = null,
    ) {
        val cleanId = roomId?.trim()?.takeIf { it.isNotEmpty() }
        val cleanName = roomName?.trim()?.takeIf { it.isNotEmpty() }
        val resolved: Pair<String, String?>? = synchronized(sourceLock) {
            if (cleanId == null) {
                roomSources.remove(sourceKey)
            } else {
                roomSources[sourceKey] = cleanId to cleanName
            }
            resolveEffectiveRoomLocked()
        }

        if (resolved == null) {
            disconnectInternal()
        } else {
            connectToRoom(roomId = resolved.first, roomName = resolved.second)
        }
    }

    /** Direct room connect helper (uses [SOURCE_MANUAL]). */
    fun connect(roomId: String, roomName: String? = null) {
        setRoomSource(SOURCE_MANUAL, roomId, roomName)
    }

    /** Disconnects all sources and resets state to [RoomChannelStatus.IDLE]. */
    fun disconnectAll() {
        synchronized(sourceLock) {
            roomSources.clear()
        }
        disconnectInternal()
    }

    fun setChatOpen(open: Boolean) {
        if (open) {
            previewClearJob?.cancel()
            previewClearJob = null
        }
        _state.update { cur ->
            if (open) {
                cur.copy(isOpen = true, unreadCount = 0, transientPreview = null)
            } else {
                cur.copy(isOpen = false)
            }
        }
    }

    fun dismissPreview() {
        previewClearJob?.cancel()
        previewClearJob = null
        _state.update { it.copy(transientPreview = null) }
    }

    fun clearError() {
        _state.update { it.copy(error = null) }
    }

    /**
     * Sends a text chat message to the active room. Returns `false` if normalized text is
     * empty or the room channel is not connected.
     */
    fun sendMessage(rawText: String): Boolean {
        val text = RoomChatProtocol.normalizeChatText(rawText) ?: return false
        val cur = _state.value
        if (cur.status != RoomChannelStatus.CONNECTED) return false
        val transport = synchronized(transportLock) { activeTransport } ?: return false

        val clientMsgId = RoomChatProtocol.normalizeClientMsgId(clientMsgIdGenerator())
            ?: RoomChatProtocol.generateClientMsgId()
        sentClientMsgIds.add(clientMsgId)

        val payload = RoomChatProtocol.encodeChatMessage(text = text, clientMsgId = clientMsgId)
        if (!transport.send(payload)) {
            sentClientMsgIds.remove(clientMsgId)
            return false
        }

        val myGen = sessionGen.get()
        val displaySelf = SyncPlayHelpers.formatDisplayName(cur.selfUserName.ifBlank { "You" })
        val entry = RoomChatEntry.Message(
            key = "c-$clientMsgId",
            clientMsgId = clientMsgId,
            userName = displaySelf,
            text = text,
            sentAt = nowIsoProvider(),
            fromSelf = true,
            status = RoomChatDeliveryStatus.SENDING,
        )
        _state.update { st ->
            if (sessionGen.get() != myGen) st else st.copy(entries = appendBounded(st.entries, entry), error = null)
        }

        if (ackTimeoutMs > 0L) {
            ackTimers.remove(clientMsgId)?.cancel()
            ackTimers[clientMsgId] = scope.launch(ioDispatcher) {
                delay(ackTimeoutMs)
                if (sessionGen.get() == myGen) {
                    markMessageStatus(myGen, clientMsgId, RoomChatDeliveryStatus.FAILED)
                }
            }
        }
        return true
    }

    /**
     * Sends a 1-tap quick reaction preset to the room (rendered on partner's mpv HUD & desktop app).
     */
    fun sendReaction(reaction: RoomReactionId): Boolean {
        val cur = _state.value
        if (cur.status != RoomChannelStatus.CONNECTED) return false
        val transport = synchronized(transportLock) { activeTransport } ?: return false

        val payload = RoomChatProtocol.encodeReactionMessage(reaction)
        if (!transport.send(payload)) return false

        val myGen = sessionGen.get()
        val displaySelf = SyncPlayHelpers.formatDisplayName(cur.selfUserName.ifBlank { "You" })
        val entry = RoomChatEntry.Reaction(
            key = "r-self-${eventSeq.incrementAndGet()}",
            userName = displaySelf,
            reactionId = reaction,
            emoji = reaction.emoji,
            label = reaction.label,
            sentAt = nowIsoProvider(),
            fromSelf = true,
        )
        _state.update { st ->
            if (sessionGen.get() != myGen) st else st.copy(entries = appendBounded(st.entries, entry), error = null)
        }
        return true
    }

    private fun resolveEffectiveRoomLocked(): Pair<String, String?>? {
        roomSources[SOURCE_PHONE_PLAYER]?.let { return it }
        roomSources[SOURCE_TV_REMOTE]?.let { return it }
        roomSources[SOURCE_MANUAL]?.let { return it }
        return roomSources.values.firstOrNull()
    }

    private fun connectToRoom(roomId: String, roomName: String?) {
        val current = _state.value
        if (current.roomId == roomId && current.status != RoomChannelStatus.IDLE) {
            if (!roomName.isNullOrBlank() && roomName != current.roomName) {
                _state.update { st ->
                    if (st.roomId == roomId) st.copy(roomName = roomName) else st
                }
            }
            return
        }

        val myGen = sessionGen.incrementAndGet()
        teardownTransportAndJobs()
        sentClientMsgIds.clear()

        _state.update { cur ->
            RoomChatUiState(
                status = RoomChannelStatus.CONNECTING,
                roomId = roomId,
                roomName = roomName ?: "SyncPlay room",
                selfUserName = cur.selfUserName,
                isOpen = cur.isOpen,
            )
        }

        runnerJob = scope.launch(ioDispatcher) {
            runSessionLoop(myGen = myGen, roomId = roomId)
        }
    }

    private fun disconnectInternal() {
        val cur = _state.value
        if (cur.status == RoomChannelStatus.IDLE && cur.roomId == null && runnerJob == null) {
            return
        }
        sessionGen.incrementAndGet()
        teardownTransportAndJobs()
        sentClientMsgIds.clear()
        _state.update { prev ->
            RoomChatUiState(selfUserName = prev.selfUserName)
        }
    }

    private suspend fun runSessionLoop(
        myGen: Int,
        roomId: String,
    ) {
        var forceRefreshToken = false
        var attempt = 0

        while (scope.isActive && sessionGen.get() == myGen) {
            val bootstrapRes = try {
                bootstrapProvider(forceRefreshToken)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                ApiResult.Error(
                    statusCode = 0,
                    message = e.message ?: "Room channel bootstrap failed",
                    cause = e,
                )
            }
            if (sessionGen.get() != myGen) break

            val bootstrap = when (bootstrapRes) {
                is ApiResult.Success -> bootstrapRes.data
                is ApiResult.Error -> {
                    val delayMs = nextReconnectDelayMs(attempt++)
                    _state.update { st ->
                        if (sessionGen.get() == myGen) {
                            st.copy(
                                status = RoomChannelStatus.RECONNECTING,
                                myPeerId = null,
                                error = bootstrapRes.message.ifBlank { "Room chat unavailable" },
                            )
                        } else {
                            st
                        }
                    }
                    delay(delayMs)
                    continue
                }
            }
            forceRefreshToken = false

            if (bootstrap.roomChannelBaseUrl.isBlank() || bootstrap.accessToken.isBlank()) {
                val delayMs = nextReconnectDelayMs(attempt++)
                _state.update { st ->
                    if (sessionGen.get() == myGen) {
                        st.copy(
                            status = RoomChannelStatus.RECONNECTING,
                            myPeerId = null,
                            error = "Room channel URL unavailable",
                        )
                    } else {
                        st
                    }
                }
                delay(delayMs)
                continue
            }

            _state.update { st ->
                if (sessionGen.get() == myGen) {
                    st.copy(selfUserName = bootstrap.userName.ifBlank { st.selfUserName })
                } else {
                    st
                }
            }

            val wsUrl = RoomChatProtocol.buildRoomChannelWebSocketUrl(
                baseRoomUrl = bootstrap.roomChannelBaseUrl,
                roomId = roomId,
                token = bootstrap.accessToken,
                deviceName = bootstrap.deviceName,
                clientId = bootstrap.clientId,
            )

            val closedSignal = CompletableDeferred<Pair<Int?, String?>>()
            var receivedWelcome = false

            val callbacks = object : RoomChannelTransportCallbacks {
                override fun onOpen() {
                    // Wait for server `welcome` before marking CONNECTED (matches RoomChannelClient.ts)
                }

                override fun onMessage(text: String) {
                    if (sessionGen.get() != myGen) return
                    val msg = RoomChatProtocol.parseServerMessage(text) ?: return
                    if (msg is RoomChannelServerMessage.Welcome) {
                        receivedWelcome = true
                        attempt = 0
                    }
                    handleServerMessage(myGen, msg)
                }

                override fun onClosed(code: Int?, reason: String?) {
                    closedSignal.complete(code to reason)
                }
            }

            val transport = try {
                transportFactory.connect(wsUrl, callbacks)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                val delayMs = nextReconnectDelayMs(attempt++)
                _state.update { st ->
                    if (sessionGen.get() == myGen) {
                        st.copy(
                            status = RoomChannelStatus.RECONNECTING,
                            myPeerId = null,
                            error = e.message ?: "Room chat connection failed",
                        )
                    } else {
                        st
                    }
                }
                delay(delayMs)
                continue
            }

            synchronized(transportLock) {
                if (sessionGen.get() != myGen) {
                    transport.close(1000, "stale")
                    return
                }
                activeTransport = transport
            }

            val (closeCode, _) = try {
                closedSignal.await()
            } catch (e: CancellationException) {
                transport.close(1000, "cancelled")
                throw e
            } finally {
                stopPingLoop()
                synchronized(transportLock) {
                    if (activeTransport === transport) activeTransport = null
                }
            }

            if (sessionGen.get() != myGen) break

            if (closeCode == 401 || closeCode == 403 || closeCode == 4401) {
                forceRefreshToken = true
            }

            val delayMs = nextReconnectDelayMs(if (receivedWelcome) 0 else attempt)
            attempt = if (receivedWelcome) 1 else attempt + 1

            _state.update { st ->
                if (sessionGen.get() == myGen) {
                    st.copy(
                        status = RoomChannelStatus.RECONNECTING,
                        myPeerId = null,
                    )
                } else {
                    st
                }
            }

            delay(delayMs)
        }
    }

    private fun handleServerMessage(
        myGen: Int,
        msg: RoomChannelServerMessage,
    ) {
        if (sessionGen.get() != myGen) return
        when (msg) {
            is RoomChannelServerMessage.Welcome -> {
                _state.update { st ->
                    if (sessionGen.get() != myGen) {
                        st
                    } else {
                        st.copy(
                            status = RoomChannelStatus.CONNECTED,
                            roomId = msg.roomId.ifBlank { st.roomId },
                            myPeerId = msg.peerId,
                            error = null,
                        )
                    }
                }
                startPingLoop(myGen)
            }

            is RoomChannelServerMessage.Chat -> {
                // Dedupe: if this matches a message we sent (via clientMsgId) or an already-present server id
                if (msg.clientMsgId != null && sentClientMsgIds.contains(msg.clientMsgId)) {
                    markMessageStatus(
                        myGen = myGen,
                        clientMsgId = msg.clientMsgId,
                        status = RoomChatDeliveryStatus.SENT,
                        serverId = msg.id,
                        sentAt = msg.sentAt,
                    )
                    return
                }

                val senderName = SyncPlayHelpers.formatDisplayName(msg.userName)
                var shouldPreview = false
                _state.update { st ->
                    if (sessionGen.get() != myGen) return@update st
                    val duplicate = st.entries.any { existing ->
                        existing is RoomChatEntry.Message && (
                            existing.serverId == msg.id ||
                                existing.key == msg.id ||
                                (msg.clientMsgId != null && existing.clientMsgId == msg.clientMsgId)
                            )
                    }
                    if (duplicate) return@update st
                    val nextEntry = RoomChatEntry.Message(
                        key = msg.id,
                        serverId = msg.id,
                        clientMsgId = msg.clientMsgId,
                        userName = senderName,
                        text = msg.text,
                        sentAt = msg.sentAt,
                        fromSelf = false,
                        status = RoomChatDeliveryStatus.SENT,
                    )
                    val nextUnread = if (st.isOpen) 0 else st.unreadCount + 1
                    shouldPreview = !st.isOpen
                    st.copy(
                        entries = appendBounded(st.entries, nextEntry),
                        unreadCount = nextUnread,
                    )
                }
                if (shouldPreview) {
                    showTransientPreview(
                        myGen = myGen,
                        preview = RoomChatPreview(
                            id = msg.id,
                            senderName = senderName,
                            text = msg.text,
                            isReaction = false,
                        ),
                    )
                }
            }

            is RoomChannelServerMessage.ChatAck -> {
                markMessageStatus(
                    myGen = myGen,
                    clientMsgId = msg.clientMsgId,
                    status = RoomChatDeliveryStatus.SENT,
                    serverId = msg.id,
                    sentAt = msg.sentAt,
                )
            }

            is RoomChannelServerMessage.Reaction -> {
                val senderName = SyncPlayHelpers.formatDisplayName(msg.userName)
                val key = "r-${msg.peerId}-${msg.sentAt}-${eventSeq.incrementAndGet()}"
                var shouldPreview = false
                _state.update { st ->
                    if (sessionGen.get() != myGen) return@update st
                    val nextEntry = RoomChatEntry.Reaction(
                        key = key,
                        userName = senderName,
                        reactionId = msg.reactionId,
                        emoji = msg.emoji,
                        label = msg.label,
                        sentAt = msg.sentAt,
                        fromSelf = false,
                    )
                    shouldPreview = !st.isOpen
                    st.copy(entries = appendBounded(st.entries, nextEntry))
                }
                if (shouldPreview) {
                    showTransientPreview(
                        myGen = myGen,
                        preview = RoomChatPreview(
                            id = key,
                            senderName = senderName,
                            text = msg.label.ifBlank { "reacted" },
                            emoji = msg.emoji,
                            isReaction = true,
                        ),
                    )
                }
            }

            is RoomChannelServerMessage.Error -> {
                if (msg.clientMsgId != null) {
                    markMessageStatus(
                        myGen = myGen,
                        clientMsgId = msg.clientMsgId,
                        status = RoomChatDeliveryStatus.FAILED,
                    )
                }
                _state.update { st ->
                    if (sessionGen.get() == myGen) st.copy(error = msg.message) else st
                }
            }

            RoomChannelServerMessage.Pong -> Unit
        }
    }

    private fun markMessageStatus(
        myGen: Int,
        clientMsgId: String,
        status: RoomChatDeliveryStatus,
        serverId: String? = null,
        sentAt: String? = null,
    ) {
        ackTimers.remove(clientMsgId)?.cancel()
        _state.update { st ->
            if (sessionGen.get() != myGen) return@update st
            st.copy(
                entries = st.entries.map { entry ->
                    if (entry is RoomChatEntry.Message &&
                        entry.clientMsgId == clientMsgId &&
                        entry.status == RoomChatDeliveryStatus.SENDING
                    ) {
                        entry.copy(
                            status = status,
                            serverId = serverId ?: entry.serverId,
                            sentAt = sentAt?.takeIf { it.isNotBlank() } ?: entry.sentAt,
                        )
                    } else {
                        entry
                    }
                },
            )
        }
    }

    private fun showTransientPreview(myGen: Int, preview: RoomChatPreview) {
        previewClearJob?.cancel()
        _state.update { st ->
            if (sessionGen.get() == myGen && !st.isOpen) {
                st.copy(transientPreview = preview)
            } else {
                st
            }
        }
        if (previewDurationMs > 0L) {
            previewClearJob = scope.launch(ioDispatcher) {
                delay(previewDurationMs)
                _state.update { st ->
                    if (st.transientPreview?.id == preview.id) {
                        st.copy(transientPreview = null)
                    } else {
                        st
                    }
                }
            }
        }
    }

    private fun startPingLoop(myGen: Int) {
        stopPingLoop()
        if (pingIntervalMs <= 0L) return
        pingJob = scope.launch(ioDispatcher) {
            while (isActive && sessionGen.get() == myGen) {
                delay(pingIntervalMs)
                if (sessionGen.get() != myGen) break
                val transport = synchronized(transportLock) { activeTransport } ?: break
                transport.send(RoomChatProtocol.encodePingMessage())
            }
        }
    }

    private fun stopPingLoop() {
        pingJob?.cancel()
        pingJob = null
    }

    private fun teardownTransportAndJobs() {
        runnerJob?.cancel()
        runnerJob = null
        stopPingLoop()
        previewClearJob?.cancel()
        previewClearJob = null
        ackTimers.values.forEach { it.cancel() }
        ackTimers.clear()
        val transport = synchronized(transportLock) {
            val prev = activeTransport
            activeTransport = null
            prev
        }
        transport?.close(1000, "Leaving room")
    }

    private fun nextReconnectDelayMs(attemptIndex: Int): Long {
        if (reconnectDelaysMs.isEmpty()) return 1_000L
        return reconnectDelaysMs[attemptIndex.coerceIn(0, reconnectDelaysMs.lastIndex)]
    }

    private fun appendBounded(
        list: List<RoomChatEntry>,
        entry: RoomChatEntry,
    ): List<RoomChatEntry> {
        val next = if (list.size >= MAX_ENTRIES) {
            list.subList(list.size - MAX_ENTRIES + 1, list.size)
        } else {
            list
        }
        return next + entry
    }

    companion object {
        const val SOURCE_PHONE_PLAYER = "phone_player"
        const val SOURCE_TV_REMOTE = "tv_remote"
        const val SOURCE_MANUAL = "manual"

        const val MAX_ENTRIES = 200
        const val DEFAULT_PING_INTERVAL_MS = 25_000L
        const val DEFAULT_ACK_TIMEOUT_MS = 8_000L
        const val DEFAULT_PREVIEW_DURATION_MS = 4_000L
        val DEFAULT_RECONNECT_DELAYS_MS = listOf(1_000L, 2_000L, 5_000L, 10_000L, 15_000L)

        fun create(
            watchPlayerRepository: WatchPlayerRepository,
            baseOkHttpClient: OkHttpClient,
            prefs: AppPrefs,
            appScope: CoroutineScope,
            clientId: String,
        ): RoomChatManager {
            val validClientId = RoomChatProtocol.normalizeClientId(clientId)
                ?: RoomChatProtocol.generateClientId()
            return RoomChatManager(
                scope = appScope,
                bootstrapProvider = { forceRefresh ->
                    val deviceName = defaultDeviceName()
                    val deviceId = buildRoomDeviceId(prefs)
                    when (
                        val res = watchPlayerRepository.bootstrapSyncPlaySession(
                            deviceId = deviceId,
                            deviceName = deviceName,
                            forceRefresh = forceRefresh,
                        )
                    ) {
                        is ApiResult.Success -> {
                            val sess = res.data
                            val baseUrl = RoomChatProtocol.deriveRoomChannelBaseUrl(
                                jellyfinUrl = sess.jellyfinUrl,
                                explicitVoiceUrl = sess.voiceSignalingUrl,
                            )
                            ApiResult.Success(
                                RoomChannelBootstrap(
                                    roomChannelBaseUrl = baseUrl,
                                    accessToken = sess.accessToken,
                                    userName = sess.userName.ifBlank { "ayush" },
                                    deviceName = deviceName,
                                    clientId = validClientId,
                                ),
                                statusCode = res.statusCode,
                            )
                        }
                        is ApiResult.Error -> res
                    }
                },
                transportFactory = OkHttpRoomChannelTransportFactory(baseOkHttpClient),
            )
        }

        private fun defaultDeviceName(): String {
            val model = runCatching { Build.MODEL?.trim() }.getOrNull().orEmpty()
            return model.ifBlank { "PC Control Android" }
        }

        private fun buildRoomDeviceId(prefs: AppPrefs): String {
            val fp = prefs.current.value.deviceFingerprint?.trim().orEmpty()
                .replace(Regex("[^0-9a-zA-Z._:-]"), "")
                .take(24)
            return if (fp.length >= 4) "pcc-room-$fp" else "pcc-room-android"
        }
    }
}
