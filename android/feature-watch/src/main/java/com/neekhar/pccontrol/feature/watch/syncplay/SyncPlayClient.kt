package com.neekhar.pccontrol.feature.watch.syncplay

import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

sealed interface SyncPlayWsEvent {
    data class Connected(val isReconnect: Boolean) : SyncPlayWsEvent
    data class Message(val message: SyncPlayWsMessage) : SyncPlayWsEvent
    data class Reconnecting(val attempt: Int, val reason: String?) : SyncPlayWsEvent
    data object Disconnected : SyncPlayWsEvent
}

sealed interface SyncPlayHttpResult<out T> {
    data class Ok<T>(val data: T, val statusCode: Int = 200) : SyncPlayHttpResult<T>
    data class Err(val statusCode: Int, val message: String) : SyncPlayHttpResult<Nothing>
}

/**
 * Transport contract for Jellyfin SyncPlay HTTP + WebSocket operations.
 */
interface SyncPlayTransport {
    val wsEvents: SharedFlow<SyncPlayWsEvent>
    val session: SyncPlaySessionBootstrapResponse?
    val isWebSocketConnected: Boolean
    fun updateSession(newSession: SyncPlaySessionBootstrapResponse)
    suspend fun ensureWebSocketConnected(timeoutMs: Long = 8_000L): Boolean
    fun triggerImmediateReconnect()
    fun disconnectWebSocket()
    suspend fun measureUtcTime(): SyncPlayHttpResult<TimeSyncSample>
    suspend fun listGroups(): SyncPlayHttpResult<List<JfGroupInfoDto>>
    suspend fun newGroup(groupName: String): SyncPlayHttpResult<JfGroupInfoDto>
    suspend fun joinGroup(groupId: String): SyncPlayHttpResult<Unit>
    suspend fun leaveGroup(): SyncPlayHttpResult<Unit>
    suspend fun setNewQueue(
        itemIds: List<String>,
        playingItemPosition: Int = 0,
        startPositionTicks: Long = 0L,
    ): SyncPlayHttpResult<Unit>
    suspend fun reportReady(
        whenUtc: String,
        positionTicks: Long,
        isPlaying: Boolean,
        playlistItemId: String,
    ): SyncPlayHttpResult<Unit>
    suspend fun reportBuffering(
        whenUtc: String,
        positionTicks: Long,
        isPlaying: Boolean,
        playlistItemId: String,
    ): SyncPlayHttpResult<Unit>
    suspend fun pause(): SyncPlayHttpResult<Unit>
    suspend fun unpause(): SyncPlayHttpResult<Unit>
    suspend fun seek(positionTicks: Long): SyncPlayHttpResult<Unit>
    suspend fun ping(pingMs: Long): SyncPlayHttpResult<Unit>
    suspend fun reportSessionPlaying(request: JfSessionPlayingRequest): SyncPlayHttpResult<Unit>
    suspend fun reportSessionStopped(request: JfSessionPlayingRequest): SyncPlayHttpResult<Unit>
}

/**
 * Direct Jellyfin SyncPlay HTTP + WebSocket client implementing the exact stock
 * jellyfin-web / jellyfin-android wire protocol against Jellyfin's SyncPlay endpoints,
 * `/GetUtcTime`, `/Sessions/Playing`, and `/socket`.
 */
class SyncPlayClient(
    baseOkHttpClient: OkHttpClient,
    private val scope: CoroutineScope,
    private val monoClockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val appVersion: String = DEFAULT_APP_VERSION,
) : SyncPlayTransport {
    private val json = SyncPlayWireParser.json

    private val httpClient: OkHttpClient = baseOkHttpClient.newBuilder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val wsClient: OkHttpClient = baseOkHttpClient.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val _wsEvents = MutableSharedFlow<SyncPlayWsEvent>(extraBufferCapacity = 64)
    override val wsEvents: SharedFlow<SyncPlayWsEvent> = _wsEvents.asSharedFlow()

    @Volatile
    override var session: SyncPlaySessionBootstrapResponse? = null
        private set

    private val wsLock = Any()
    private var activeWebSocket: WebSocket? = null
    private var wsRunnerJob: Job? = null
    private var keepAliveJob: Job? = null
    private var currentConnectedSignal: CompletableDeferred<Boolean>? = null
    private var reconnectWakeup: CompletableDeferred<Unit>? = null
    @Volatile
    private var wsConnected: Boolean = false
    @Volatile
    private var keepAliveIntervalMs: Long = DEFAULT_KEEPALIVE_MS

    override val isWebSocketConnected: Boolean
        get() = wsConnected

    override fun updateSession(newSession: SyncPlaySessionBootstrapResponse) {
        session = newSession
    }

    fun buildAuthHeader(sess: SyncPlaySessionBootstrapResponse): String {
        val devName = sess.deviceName.ifBlank { defaultDeviceName() }.replace("\"", " ").trim()
        val devId = sess.deviceId.ifBlank { "pc-control-android" }.replace("\"", " ").trim()
        val ver = appVersion.ifBlank { DEFAULT_APP_VERSION }
        return buildString {
            append("MediaBrowser Client=\"PC Control\"")
            append(", Device=\"").append(devName).append("\"")
            append(", DeviceId=\"").append(devId).append("\"")
            append(", Version=\"").append(ver).append("\"")
            append(", Token=\"").append(sess.accessToken).append("\"")
        }
    }

    // ------------------------------------------------------------------ WebSocket lifecycle

    /**
     * Ensures the Jellyfin `/socket` WebSocket is connected for the current [session],
     * automatically reconnecting with exponential backoff until [disconnectWebSocket] is called.
     */
    override suspend fun ensureWebSocketConnected(timeoutMs: Long = 8_000L): Boolean {
        val sess = session ?: return false
        if (sess.jellyfinUrl.isBlank() || sess.accessToken.isBlank()) return false

        val waitSignal: CompletableDeferred<Boolean>
        val wakeToTrigger: CompletableDeferred<Unit>?
        synchronized(wsLock) {
            if (wsConnected && activeWebSocket != null) {
                return true
            }
            if (wsRunnerJob?.isActive == true) {
                val existing = currentConnectedSignal
                waitSignal = if (existing != null && !existing.isCompleted) {
                    existing
                } else {
                    CompletableDeferred<Boolean>().also { currentConnectedSignal = it }
                }
                wakeToTrigger = reconnectWakeup
            } else {
                waitSignal = CompletableDeferred()
                currentConnectedSignal = waitSignal
                wakeToTrigger = null
                wsRunnerJob = scope.launch(Dispatchers.IO) {
                    runWebSocketLoop()
                }
            }
        }
        wakeToTrigger?.complete(Unit)
        return withTimeoutOrNull(timeoutMs) { waitSignal.await() } == true
    }

    /**
     * Wakes up any pending WebSocket reconnect backoff immediately when connectivity returns
     * (or restarts the WebSocket loop if it is not currently active).
     */
    override fun triggerImmediateReconnect() {
        val sess = session ?: return
        if (sess.jellyfinUrl.isBlank() || sess.accessToken.isBlank()) return
        val wake: CompletableDeferred<Unit>?
        synchronized(wsLock) {
            if (wsConnected && activeWebSocket != null) return
            wake = reconnectWakeup
            if (wsRunnerJob?.isActive != true) {
                if (currentConnectedSignal == null || currentConnectedSignal?.isCompleted == true) {
                    currentConnectedSignal = CompletableDeferred()
                }
                wsRunnerJob = scope.launch(Dispatchers.IO) {
                    runWebSocketLoop()
                }
            }
        }
        wake?.complete(Unit)
    }

    override fun disconnectWebSocket() {
        val jobToCancel: Job?
        val kaToCancel: Job?
        val wsToClose: WebSocket?
        val signalToFail: CompletableDeferred<Boolean>?
        val wakeToCancel: CompletableDeferred<Unit>?
        synchronized(wsLock) {
            wsConnected = false
            jobToCancel = wsRunnerJob
            wsRunnerJob = null
            kaToCancel = keepAliveJob
            keepAliveJob = null
            wsToClose = activeWebSocket
            activeWebSocket = null
            signalToFail = currentConnectedSignal
            currentConnectedSignal = null
            wakeToCancel = reconnectWakeup
            reconnectWakeup = null
        }
        signalToFail?.complete(false)
        wakeToCancel?.complete(Unit)
        kaToCancel?.cancel()
        jobToCancel?.cancel()
        runCatching { wsToClose?.close(1000, "client closing") }
        _wsEvents.tryEmit(SyncPlayWsEvent.Disconnected)
    }

    private suspend fun runWebSocketLoop() {
        var attempt = 0
        var backoffMs = INITIAL_WS_BACKOFF_MS
        var hadConnectedBefore = false

        while (scope.isActive) {
            val sess = session
            if (sess == null || sess.jellyfinUrl.isBlank() || sess.accessToken.isBlank()) {
                break
            }

            val wsUrl = buildWebSocketUrl(sess.jellyfinUrl, sess.accessToken, sess.deviceId)
            val request = Request.Builder()
                .url(wsUrl)
                .header("Authorization", buildAuthHeader(sess))
                .build()

            val ended = CompletableDeferred<String?>()
            val listener = object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val isReconnect = hadConnectedBefore
                    hadConnectedBefore = true
                    attempt = 0
                    backoffMs = INITIAL_WS_BACKOFF_MS
                    wsConnected = true
                    synchronized(wsLock) {
                        currentConnectedSignal?.complete(true)
                        startKeepAliveLocked(webSocket)
                    }
                    _wsEvents.tryEmit(SyncPlayWsEvent.Connected(isReconnect = isReconnect))
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val parsed = SyncPlayWireParser.parseWebSocketMessage(text) ?: return
                    if (parsed is SyncPlayWsMessage.ForceKeepAlive) {
                        val nextMs = ((parsed.intervalSeconds.coerceAtLeast(10) / 2L) * 1_000L)
                            .coerceIn(10_000L, 30_000L)
                        keepAliveIntervalMs = nextMs
                        return
                    }
                    if (parsed is SyncPlayWsMessage.KeepAlive) {
                        // Never echo server KeepAlive frames back (avoids Jellyfin WS ping-pong loop).
                        return
                    }
                    _wsEvents.tryEmit(SyncPlayWsEvent.Message(parsed))
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    runCatching { webSocket.close(1000, null) }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    wsConnected = false
                    stopKeepAlive()
                    ended.complete(reason.ifBlank { "Closed ($code)" })
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    wsConnected = false
                    stopKeepAlive()
                    val reason = t.message ?: response?.let { "HTTP ${it.code}" } ?: "Connection failed"
                    ended.complete(reason)
                }
            }

            val ws = wsClient.newWebSocket(request, listener)
            synchronized(wsLock) {
                activeWebSocket = ws
            }

            val failureReason = try {
                ended.await()
            } catch (e: CancellationException) {
                runCatching { ws.close(1000, "cancelled") }
                throw e
            } finally {
                stopKeepAlive()
                synchronized(wsLock) {
                    if (activeWebSocket === ws) {
                        activeWebSocket = null
                    }
                }
            }

            if (!scope.isActive) break
            attempt += 1
            _wsEvents.tryEmit(SyncPlayWsEvent.Reconnecting(attempt = attempt, reason = failureReason))
            val wake = CompletableDeferred<Unit>()
            synchronized(wsLock) {
                reconnectWakeup = wake
            }
            try {
                val wokeEarly = withTimeoutOrNull(backoffMs) { wake.await() } != null
                backoffMs = if (wokeEarly) {
                    INITIAL_WS_BACKOFF_MS
                } else {
                    (backoffMs * 2L).coerceAtMost(MAX_WS_BACKOFF_MS)
                }
            } finally {
                synchronized(wsLock) {
                    if (reconnectWakeup === wake) {
                        reconnectWakeup = null
                    }
                }
            }
        }
    }

    private fun startKeepAliveLocked(webSocket: WebSocket) {
        keepAliveJob?.cancel()
        keepAliveJob = scope.launch(Dispatchers.IO) {
            while (isActive && wsConnected) {
                delay(keepAliveIntervalMs)
                if (!wsConnected) break
                runCatching { webSocket.send("""{"MessageType":"KeepAlive"}""") }
            }
        }
    }

    private fun stopKeepAlive() {
        val ka: Job?
        synchronized(wsLock) {
            ka = keepAliveJob
            keepAliveJob = null
        }
        ka?.cancel()
    }

    // ------------------------------------------------------------------ Jellyfin HTTP endpoints

    override suspend fun measureUtcTime(): SyncPlayHttpResult<TimeSyncSample> {
        val t0 = monoClockMs()
        val res = executeJson(
            method = "GET",
            path = "/GetUtcTime",
            requestBodyJson = null,
            responseSerializer = JfUtcTimeResponse.serializer(),
        )
        val t3 = monoClockMs()
        return when (res) {
            is SyncPlayHttpResult.Err -> res
            is SyncPlayHttpResult.Ok -> {
                val t1 = SyncPlayTimeSyncEstimator.parseServerIsoToEpochMs(res.data.requestReceptionTime)
                val t2 = SyncPlayTimeSyncEstimator.parseServerIsoToEpochMs(res.data.responseTransmissionTime)
                if (t1 == null || t2 == null) {
                    SyncPlayHttpResult.Err(500, "Invalid GetUtcTime response")
                } else {
                    SyncPlayHttpResult.Ok(
                        TimeSyncSample(
                            t0MonoMs = t0,
                            t1ServerMs = t1,
                            t2ServerMs = t2,
                            t3MonoMs = t3.coerceAtLeast(t0),
                        ),
                    )
                }
            }
        }
    }

    override suspend fun listGroups(): SyncPlayHttpResult<List<JfGroupInfoDto>> =
        executeJson(
            method = "GET",
            path = "/SyncPlay/List",
            requestBodyJson = null,
            responseSerializer = ListSerializer(JfGroupInfoDto.serializer()),
        )

    override suspend fun newGroup(groupName: String): SyncPlayHttpResult<JfGroupInfoDto> =
        executeJson(
            method = "POST",
            path = "/SyncPlay/New",
            requestBodyJson = json.encodeToString(
                JfNewGroupRequestDto.serializer(),
                JfNewGroupRequestDto(groupName = groupName),
            ),
            responseSerializer = JfGroupInfoDto.serializer(),
        )

    override suspend fun joinGroup(groupId: String): SyncPlayHttpResult<Unit> =
        executeEmpty(
            method = "POST",
            path = "/SyncPlay/Join",
            requestBodyJson = json.encodeToString(
                JfJoinGroupRequestDto.serializer(),
                JfJoinGroupRequestDto(groupId = groupId),
            ),
        )

    override suspend fun leaveGroup(): SyncPlayHttpResult<Unit> =
        executeEmpty(method = "POST", path = "/SyncPlay/Leave", requestBodyJson = null)

    override suspend fun setNewQueue(
        itemIds: List<String>,
        playingItemPosition: Int = 0,
        startPositionTicks: Long = 0L,
    ): SyncPlayHttpResult<Unit> =
        executeEmpty(
            method = "POST",
            path = "/SyncPlay/SetNewQueue",
            requestBodyJson = json.encodeToString(
                JfPlayRequestDto.serializer(),
                JfPlayRequestDto(
                    playingQueue = itemIds,
                    playingItemPosition = playingItemPosition,
                    startPositionTicks = startPositionTicks.coerceAtLeast(0L),
                ),
            ),
        )

    override suspend fun reportReady(
        whenUtc: String,
        positionTicks: Long,
        isPlaying: Boolean,
        playlistItemId: String,
    ): SyncPlayHttpResult<Unit> =
        executeEmpty(
            method = "POST",
            path = "/SyncPlay/Ready",
            requestBodyJson = json.encodeToString(
                JfReadyRequestDto.serializer(),
                JfReadyRequestDto(
                    whenUtc = whenUtc,
                    positionTicks = positionTicks.coerceAtLeast(0L),
                    isPlaying = isPlaying,
                    playlistItemId = playlistItemId,
                ),
            ),
        )

    override suspend fun reportBuffering(
        whenUtc: String,
        positionTicks: Long,
        isPlaying: Boolean,
        playlistItemId: String,
    ): SyncPlayHttpResult<Unit> =
        executeEmpty(
            method = "POST",
            path = "/SyncPlay/Buffering",
            requestBodyJson = json.encodeToString(
                JfBufferRequestDto.serializer(),
                JfBufferRequestDto(
                    whenUtc = whenUtc,
                    positionTicks = positionTicks.coerceAtLeast(0L),
                    isPlaying = isPlaying,
                    playlistItemId = playlistItemId,
                ),
            ),
        )

    override suspend fun pause(): SyncPlayHttpResult<Unit> =
        executeEmpty(method = "POST", path = "/SyncPlay/Pause", requestBodyJson = null)

    override suspend fun unpause(): SyncPlayHttpResult<Unit> =
        executeEmpty(method = "POST", path = "/SyncPlay/Unpause", requestBodyJson = null)

    override suspend fun seek(positionTicks: Long): SyncPlayHttpResult<Unit> =
        executeEmpty(
            method = "POST",
            path = "/SyncPlay/Seek",
            requestBodyJson = json.encodeToString(
                JfSeekRequestDto.serializer(),
                JfSeekRequestDto(positionTicks = positionTicks.coerceAtLeast(0L)),
            ),
        )

    override suspend fun ping(pingMs: Long): SyncPlayHttpResult<Unit> =
        executeEmpty(
            method = "POST",
            path = "/SyncPlay/Ping",
            requestBodyJson = json.encodeToString(
                JfPingRequestDto.serializer(),
                JfPingRequestDto(ping = pingMs.coerceAtLeast(0L)),
            ),
        )

    override suspend fun reportSessionPlaying(request: JfSessionPlayingRequest): SyncPlayHttpResult<Unit> =
        executeEmpty(
            method = "POST",
            path = "/Sessions/Playing",
            requestBodyJson = json.encodeToString(JfSessionPlayingRequest.serializer(), request),
        )

    override suspend fun reportSessionStopped(request: JfSessionPlayingRequest): SyncPlayHttpResult<Unit> =
        executeEmpty(
            method = "POST",
            path = "/Sessions/Playing/Stopped",
            requestBodyJson = json.encodeToString(JfSessionPlayingRequest.serializer(), request),
        )

    // ------------------------------------------------------------------ Internal HTTP execution

    private suspend fun <T> executeJson(
        method: String,
        path: String,
        requestBodyJson: String?,
        responseSerializer: KSerializer<T>,
    ): SyncPlayHttpResult<T> {
        return when (val raw = executeRaw(method, path, requestBodyJson)) {
            is SyncPlayHttpResult.Err -> raw
            is SyncPlayHttpResult.Ok -> {
                runCatching {
                    json.decodeFromString(responseSerializer, raw.data)
                }.fold(
                    onSuccess = { SyncPlayHttpResult.Ok(it, raw.statusCode) },
                    onFailure = { SyncPlayHttpResult.Err(raw.statusCode, "Invalid Jellyfin JSON: ${it.message}") },
                )
            }
        }
    }

    private suspend fun executeEmpty(
        method: String,
        path: String,
        requestBodyJson: String?,
    ): SyncPlayHttpResult<Unit> {
        return when (val raw = executeRaw(method, path, requestBodyJson)) {
            is SyncPlayHttpResult.Err -> raw
            is SyncPlayHttpResult.Ok -> SyncPlayHttpResult.Ok(Unit, raw.statusCode)
        }
    }

    private suspend fun executeRaw(
        method: String,
        path: String,
        requestBodyJson: String?,
    ): SyncPlayHttpResult<String> = withContext(Dispatchers.IO) {
        val sess = session
            ?: return@withContext SyncPlayHttpResult.Err(0, "SyncPlay session not initialized")
        val base = sess.jellyfinUrl.trimEnd('/')
        if (base.isEmpty()) {
            return@withContext SyncPlayHttpResult.Err(0, "Missing Jellyfin URL")
        }
        val url = "$base$path"
        val reqBody = when {
            requestBodyJson != null -> requestBodyJson.toRequestBody(JSON_MEDIA_TYPE)
            method == "POST" || method == "PUT" -> ByteArray(0).toRequestBody(null)
            else -> null
        }
        val req = Request.Builder()
            .url(url)
            .header("Authorization", buildAuthHeader(sess))
            .header("Accept", "application/json")
            .method(method, reqBody)
            .build()

        try {
            val call = httpClient.newCall(req)
            val response = call.awaitResponse()
            response.use { resp ->
                val bodyText = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    SyncPlayHttpResult.Ok(bodyText, resp.code)
                } else {
                    SyncPlayHttpResult.Err(
                        statusCode = resp.code,
                        message = bodyText.trim().take(200).ifBlank { "Jellyfin HTTP ${resp.code}" },
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SyncPlayHttpResult.Err(0, e.message ?: "Cannot reach Jellyfin server")
        }
    }

    private suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    if (cont.isActive) {
                        cont.resume(response)
                    } else {
                        response.close()
                    }
                }
            },
        )
    }

    companion object {
        const val DEFAULT_APP_VERSION = "2.28.0"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val DEFAULT_KEEPALIVE_MS = 25_000L
        private const val INITIAL_WS_BACKOFF_MS = 1_500L
        private const val MAX_WS_BACKOFF_MS = 20_000L

        fun defaultDeviceName(): String {
            val model = runCatching { Build.MODEL?.trim() }.getOrNull().orEmpty()
            return model.ifBlank { "Android" }
        }

        fun buildWebSocketUrl(jellyfinUrl: String, accessToken: String, deviceId: String): String {
            val clean = jellyfinUrl.trim().trimEnd('/')
            val wsBase = when {
                clean.startsWith("https://", ignoreCase = true) -> "wss://${clean.substring(8)}"
                clean.startsWith("http://", ignoreCase = true) -> "ws://${clean.substring(7)}"
                else -> clean
            }
            val encTok = URLEncoder.encode(accessToken, "UTF-8")
            val encDev = URLEncoder.encode(deviceId, "UTF-8")
            return "$wsBase/socket?api_key=$encTok&deviceId=$encDev"
        }
    }
}
