package com.neekhar.pccontrol.feature.chat

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.ui.graphics.asImageBitmap
import com.neekhar.pccontrol.core.network.ApiResult
import com.neekhar.pccontrol.core.network.ApiTransport
import com.neekhar.pccontrol.core.network.PcApiClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Request
import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min

/**
 * Authenticated network repository for Remote Browser Handoff (`/pc/api/browser-handoff/...`).
 *
 * Uses [PcApiClient] so Tailscale / Cloudflare Access (`api.neekhar.dev`) transport resolution,
 * Bearer auth, and failover work identically to Chat.
 *
 * Privacy invariant: NEVER logs keystrokes or text payloads sent to `/input`.
 */
class BrowserHandoffRepository(
    private val apiClient: PcApiClient,
) {
    private val json: Json get() = apiClient.json

    /** Null means the refresh failed. Only an authoritative empty list dismisses all cards. */
    suspend fun getActiveHandoffs(timeoutMs: Long = 8_000L): List<BrowserHandoffSession>? {
        return when (
            val res = apiClient.getJson<BrowserHandoffActiveResponse>(
                pathOrUrl = "/pc/api/browser-handoff/active",
                timeoutMs = timeoutMs,
            )
        ) {
            is ApiResult.Success -> res.data.takeIf { it.reachable }?.sessions?.filter { it.isActive }
            is ApiResult.Error -> null
        }
    }

    suspend fun getHandoff(id: String, timeoutMs: Long = 8_000L): BrowserHandoffSession? {
        val encoded = URLEncoder.encode(id.trim(), StandardCharsets.UTF_8.name())
        return when (
            val res = apiClient.getJson<BrowserHandoffSession>(
                pathOrUrl = "/pc/api/browser-handoff/$encoded",
                timeoutMs = timeoutMs,
            )
        ) {
            is ApiResult.Success -> res.data
            is ApiResult.Error -> null
        }
    }

    suspend fun sendInput(id: String, event: BrowserHandoffInputEvent): Boolean =
        sendInput(id, listOf(event))

    suspend fun sendInput(id: String, events: List<BrowserHandoffInputEvent>): Boolean {
        if (events.isEmpty()) return true
        val encoded = URLEncoder.encode(id.trim(), StandardCharsets.UTF_8.name())
        val req = if (events.size == 1) {
            BrowserHandoffInputRequest(event = events.first())
        } else {
            BrowserHandoffInputRequest(events = events)
        }
        return when (
            apiClient.postJson<BrowserHandoffInputRequest, Unit>(
                pathOrUrl = "/pc/api/browser-handoff/$encoded/input",
                body = req,
                timeoutMs = INPUT_TIMEOUT_MS,
            )
        ) {
            is ApiResult.Success -> true
            is ApiResult.Error -> false
        }
    }

    suspend fun completeHandoff(
        id: String,
        status: String,
        note: String? = null,
    ): Boolean {
        val encoded = URLEncoder.encode(id.trim(), StandardCharsets.UTF_8.name())
        val req = BrowserHandoffCompleteRequest(
            status = status,
            note = note?.takeIf { it.isNotBlank() },
        )
        return when (
            apiClient.postJson<BrowserHandoffCompleteRequest, Unit>(
                pathOrUrl = "/pc/api/browser-handoff/$encoded/complete",
                body = req,
                timeoutMs = COMPLETE_TIMEOUT_MS,
            )
        ) {
            is ApiResult.Success -> true
            is ApiResult.Error -> false
        }
    }

    /**
     * Streams live `state` and `frame` SSE events from `/pc/api/browser-handoff/<id>/stream`.
     * Base64 JPEG decoding + BitmapFactory decoding run strictly on [Dispatchers.Default]
     * off the main thread. Reconnects automatically while the handoff remains active and closes
     * cleanly on terminal states, HTTP 404/410, or collector cancellation.
     */
    fun streamHandoff(id: String): Flow<HandoffStreamEvent> = channelFlow {
        val encodedId = URLEncoder.encode(id.trim(), StandardCharsets.UTF_8.name())
        val activeCallRef = AtomicReference<Call?>(null)
        val activeTransportRef = AtomicReference<ApiTransport?>(null)
        val transportSwitched = AtomicBoolean(false)

        val transportWatcher = launch(Dispatchers.IO) {
            apiClient.activeTransport.drop(1).collect { newTransport ->
                val opened = activeTransportRef.get()
                if (opened != null && newTransport != opened) {
                    transportSwitched.set(true)
                    activeCallRef.get()?.cancel()
                }
            }
        }

        try {
            var retryDelayMs = INITIAL_RETRY_MS
            var sessionEnded = false

            while (currentCoroutineContext().isActive && !sessionEnded) {
                transportSwitched.set(false)
                val target = apiClient.resolveApiTarget()
                activeTransportRef.set(target.transport)

                val reqBuilder = Request.Builder()
                    .url("${target.baseUrl}/pc/api/browser-handoff/$encodedId/stream")
                    .header("Accept", "text/event-stream")
                    .header("Cache-Control", "no-cache")
                    .header("User-Agent", PcApiClient.USER_AGENT)
                for ((k, v) in target.headers) {
                    reqBuilder.header(k, v)
                }

                val sseClient = apiClient.okHttpClient.newBuilder()
                    .connectTimeout(
                        if (target.transport == ApiTransport.TAILSCALE) 2_500L else 12_000L,
                        TimeUnit.MILLISECONDS,
                    )
                    .readTimeout(STREAM_READ_WATCHDOG_SEC, TimeUnit.SECONDS)
                    .writeTimeout(15, TimeUnit.SECONDS)
                    .callTimeout(0, TimeUnit.MILLISECONDS)
                    .build()

                val call = sseClient.newCall(reqBuilder.build())
                activeCallRef.set(call)
                var connectedEmitted = false
                var sawHttpResponse = false
                var lastError: String? = null

                try {
                    call.execute().use { resp ->
                        sawHttpResponse = true
                        if (resp.code == 404 || resp.code == 410) {
                            sessionEnded = true
                            send(HandoffStreamEvent.Closed)
                            return@use
                        }
                        if (!resp.isSuccessful) {
                            throw IOException("HTTP ${resp.code}")
                        }
                        val source = resp.body?.source() ?: throw IOException("Empty SSE body")
                        connectedEmitted = true
                        retryDelayMs = INITIAL_RETRY_MS
                        send(HandoffStreamEvent.ConnectionChanged(connected = true))

                        var currentEventName = "message"
                        val dataBuilder = StringBuilder()

                        while (currentCoroutineContext().isActive && !source.exhausted()) {
                            val line = source.readUtf8Line() ?: break
                            when {
                                line.isEmpty() -> {
                                    if (dataBuilder.isNotEmpty()) {
                                        val payload = dataBuilder.toString()
                                        dataBuilder.clear()
                                        val evName = currentEventName
                                        currentEventName = "message"
                                        when (evName) {
                                            "state" -> {
                                                val parsed = runCatching {
                                                    json.decodeFromString<BrowserHandoffSession>(payload)
                                                }.getOrNull()
                                                if (parsed != null) {
                                                    send(HandoffStreamEvent.State(parsed))
                                                    if (!parsed.isActive) {
                                                        sessionEnded = true
                                                        send(HandoffStreamEvent.Closed)
                                                        break
                                                    }
                                                }
                                            }
                                            "frame" -> {
                                                val decoded = decodeFrameOffMain(payload)
                                                if (decoded != null) {
                                                    send(decoded)
                                                }
                                            }
                                        }
                                    } else {
                                        currentEventName = "message"
                                    }
                                }
                                line.startsWith(":") -> Unit // keepalive comment
                                line.startsWith("event:") -> {
                                    currentEventName = line.substring(6).trim().ifEmpty { "message" }
                                }
                                line.startsWith("data:") -> {
                                    val chunk = line.substring(5).let {
                                        if (it.startsWith(" ")) it.substring(1) else it
                                    }
                                    if (dataBuilder.isNotEmpty()) dataBuilder.append('\n')
                                    dataBuilder.append(chunk)
                                }
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    call.cancel()
                    throw e
                } catch (e: Exception) {
                    lastError = e.message ?: e.javaClass.simpleName
                    if (!sawHttpResponse &&
                        !transportSwitched.get() &&
                        target.transport == ApiTransport.TAILSCALE
                    ) {
                        apiClient.reportTailscaleFailure()
                        if (apiClient.activeTransport.value == ApiTransport.CLOUDFLARE) {
                            transportSwitched.set(true)
                        }
                    }
                } finally {
                    activeCallRef.compareAndSet(call, null)
                    if (connectedEmitted && !sessionEnded) {
                        send(HandoffStreamEvent.ConnectionChanged(connected = false, error = lastError))
                    }
                }

                if (sessionEnded || !currentCoroutineContext().isActive) break
                if (transportSwitched.getAndSet(false)) {
                    retryDelayMs = INITIAL_RETRY_MS
                    continue
                }
                delay(retryDelayMs)
                retryDelayMs = min(retryDelayMs * 2L, MAX_RETRY_MS)
            }
        } finally {
            transportWatcher.cancel()
            activeCallRef.getAndSet(null)?.cancel()
        }
    }.flowOn(Dispatchers.IO)

    private suspend fun decodeFrameOffMain(rawJson: String): HandoffStreamEvent.Frame? =
        withContext(Dispatchers.Default) {
            val frame = runCatching {
                json.decodeFromString<BrowserHandoffFrame>(rawJson)
            }.getOrNull() ?: return@withContext null
            if (frame.b64.isBlank()) return@withContext null
            val bytes = runCatching {
                Base64.decode(frame.b64, Base64.DEFAULT)
            }.getOrNull() ?: return@withContext null
            if (bytes.isEmpty()) return@withContext null
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@withContext null
            HandoffStreamEvent.Frame(
                seq = frame.seq,
                bitmap = bmp.asImageBitmap(),
                width = frame.width.takeIf { it > 0 } ?: bmp.width,
                height = frame.height.takeIf { it > 0 } ?: bmp.height,
                deviceWidth = frame.deviceWidth,
                deviceHeight = frame.deviceHeight,
                timestampMs = frame.timestampMs,
            )
        }

    companion object {
        private const val INPUT_TIMEOUT_MS = 6_000L
        private const val COMPLETE_TIMEOUT_MS = 10_000L
        private const val INITIAL_RETRY_MS = 1_000L
        private const val MAX_RETRY_MS = 10_000L
        private const val STREAM_READ_WATCHDOG_SEC = 35L
    }
}
