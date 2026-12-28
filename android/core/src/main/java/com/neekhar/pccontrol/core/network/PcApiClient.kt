package com.neekhar.pccontrol.core.network

import com.neekhar.pccontrol.core.storage.AppPrefs
import com.neekhar.pccontrol.core.storage.AppPrefsSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Cache
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import okio.Buffer
import okio.BufferedSink
import okio.ForwardingSink
import okio.buffer
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Shared HTTP & SSE client for PC Control.
 *
 * Transport rules:
 * - All `/pc/api/...` requests route through the unified dynamic transport ([ApiTransport.CLOUDFLARE]
 *   at `apiUrl` with dual Cloudflare Access + API Bearer auth, or [ApiTransport.TAILSCALE] at
 *   `serverUrl` when promoted via a one-shot 500 ms probe while Tailscale VPN is active).
 * - If a request over [ApiTransport.TAILSCALE] fails with a network/connection error
 *   (`statusCode == 0`), the client immediately flips active transport to [ApiTransport.CLOUDFLARE]
 *   and retries seamlessly.
 * - Auth headers (`Authorization`, `CF-Access-Client-Id`, `CF-Access-Client-Secret`) are strictly
 *   scoped to `apiUrl`'s exact origin (scheme + host + port) and never sent to Tailscale or
 *   external hosts.
 * - Video streaming (go2rtc WebRTC `/api/ws`, `/api/frame.jpeg`, HLS replay `/rec/...`) stays
 *   explicitly pinned to [tailscaleBaseUrl].
 */
class PcApiClient(
    private val prefs: AppPrefs,
    okHttpClient: OkHttpClient? = null,
    private val getRetryBackoffMs: Long = GET_RETRY_BACKOFF_MS,
    transportManager: ApiTransportManager? = null,
) {
    val json: Json = DefaultJson

    val okHttpClient: OkHttpClient = okHttpClient ?: createDefaultOkHttpClient(prefs)
    private val timeoutClients = ConcurrentHashMap<Pair<Long, Long?>, OkHttpClient>()
    private val sharedSseScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sharedSseEventFlows = ConcurrentHashMap<String, SharedFlow<SseEvent>>()

    val sseOkHttpClient: OkHttpClient = this.okHttpClient.newBuilder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val mediaStreamingOkHttpClient: OkHttpClient by lazy {
        this.okHttpClient.newBuilder()
            .cache(null)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    /**
     * OkHttpClient derived from [okHttpClient] so ExoPlayer media streams share the warm
     * HTTP/2 connection pool and dispatcher without an overall call timeout.
     */
    fun mediaStreamingClient(): OkHttpClient = mediaStreamingOkHttpClient

    private val transportManager: ApiTransportManager = transportManager ?: ApiTransportManager(
        prefs = prefs,
        probeClient = this.okHttpClient,
    )

    /** Live active API transport ([ApiTransport.CLOUDFLARE] vs [ApiTransport.TAILSCALE]). */
    val activeTransport: StateFlow<ApiTransport>
        get() = transportManager.activeTransport

    fun reprobeTransport() {
        transportManager.reprobeNow()
    }

    fun reportTailscaleFailure() {
        transportManager.reportTailscaleFailure()
    }

    /**
     * Evicts idle pooled HTTP/1.1 & HTTP/2 connections so the next request opens a fresh socket
     * (e.g. after Doze / lock-screen wake or stale Tailscale Serve `GOAWAY` / socket errors).
     */
    fun evictIdleConnections() {
        runCatching { okHttpClient.connectionPool.evictAll() }
    }

    /** Explicit Tailscale Serve origin (no trailing slash) for WebRTC cams, HLS replay & port links. */
    val tailscaleBaseUrl: String
        get() = prefs.current.value.serverUrl

    /**
     * Tailscale Serve origin (alias of [tailscaleBaseUrl]) kept for direct-media & port-link callers
     * (`/api/ws`, `/api/frame.jpeg`, `/rec/...`, `:7878`, `:8989`).
     */
    val baseUrl: String
        get() = tailscaleBaseUrl

    /** Active API origin for `/pc/api/...` calls (Cloudflare `apiUrl` or Tailscale `serverUrl`). */
    val apiBaseUrl: String
        get() = resolveApiTarget(prefs.current.value).baseUrl

    /** Active chat origin (now unified with [apiBaseUrl]). */
    val chatBaseUrl: String
        get() = apiBaseUrl

    /** Configured public API Bearer token (falls back to legacy chatToken if unset). */
    val chatToken: String
        get() = prefs.current.value.apiToken.ifBlank { prefs.current.value.chatToken }

    /**
     * Resolves the current unified API target (transport + origin + strictly scoped auth headers).
     */
    fun resolveApiTarget(
        snapshot: AppPrefsSnapshot = prefs.current.value,
        forceTailscale: Boolean = false,
    ): ResolvedApiTarget {
        val tailscaleHeaders = if (snapshot.userToken.isNotBlank()) {
            mapOf("Authorization" to "Bearer ${snapshot.userToken.trim()}")
        } else {
            emptyMap()
        }
        if (forceTailscale || !snapshot.isPublicApiConfigured) {
            return ResolvedApiTarget(
                transport = ApiTransport.TAILSCALE,
                baseUrl = snapshot.serverUrl.trim().trimEnd('/'),
                headers = tailscaleHeaders,
            )
        }
        return when (transportManager.resolveTransport(snapshot)) {
            ApiTransport.CLOUDFLARE -> ResolvedApiTarget(
                transport = ApiTransport.CLOUDFLARE,
                baseUrl = snapshot.apiUrl.trim().trimEnd('/'),
                headers = buildCloudflareAuthHeaders(snapshot),
            )
            ApiTransport.TAILSCALE -> ResolvedApiTarget(
                transport = ApiTransport.TAILSCALE,
                baseUrl = snapshot.serverUrl.trim().trimEnd('/'),
                headers = tailscaleHeaders,
            )
        }
    }

    fun resolveChatTarget(snapshot: AppPrefsSnapshot = prefs.current.value): ResolvedChatTarget {
        val target = resolveApiTarget(snapshot)
        return ResolvedChatTarget(
            baseUrl = target.baseUrl,
            headers = target.headers,
            isCustom = target.transport == ApiTransport.CLOUDFLARE,
        )
    }

    /**
     * Resolves a relative or absolute path:
     * - Relative `/pc/...` paths use the active API origin ([apiBaseUrl]).
     * - Other relative paths (e.g. `/api/frame.jpeg`, `/rec/...`) use [tailscaleBaseUrl].
     */
    fun resolveUrl(pathOrUrl: String, useChatTarget: Boolean = false): String {
        val trimmed = pathOrUrl.trim()
        if (HTTP_PREFIX.containsMatchIn(trimmed)) return trimmed
        val normalizedPath = if (trimmed.startsWith("/")) trimmed else "/$trimmed"
        val origin = if (useChatTarget || isPcApiPath(normalizedPath)) apiBaseUrl else tailscaleBaseUrl
        return "$origin$normalizedPath"
    }

    /**
     * Resolves an authenticated API image URL (e.g. `/pc/api/notify/image/...`,
     * `/pc/api/catdetect/snaps/...`, `/pc/api/chat/file/...`, `/pc/api/jellyfin/image/...`)
     * returning `(url, headers)` with Cloudflare auth headers attached ONLY when targeting `apiUrl`.
     */
    fun resolveAuthenticatedImage(
        pathOrUrl: String,
        snapshot: AppPrefsSnapshot = prefs.current.value,
    ): Pair<String, Map<String, String>> {
        val trimmed = pathOrUrl.trim()
        if (trimmed.isEmpty()) return "" to emptyMap()
        val isAbsolute = HTTP_PREFIX.containsMatchIn(trimmed)
        if (isAbsolute) {
            val headers = if (snapshot.isPublicApiConfigured && isSameOrigin(trimmed, snapshot.apiUrl)) {
                buildCloudflareAuthHeaders(snapshot)
            } else {
                emptyMap()
            }
            return trimmed to headers
        }
        val normalizedPath = if (trimmed.startsWith("/")) trimmed else "/$trimmed"
        return if (isPcApiPath(normalizedPath)) {
            val target = resolveApiTarget(snapshot)
            "${target.baseUrl}$normalizedPath" to target.headers
        } else {
            "${snapshot.serverUrl.trim().trimEnd('/')}$normalizedPath" to emptyMap()
        }
    }

    /**
     * Resolves a chat attachment URL (relative or absolute) and returns its URL plus any
     * auth headers required (scoped strictly to the Cloudflare API origin).
     */
    fun resolveChatAttachment(url: String): Pair<String, Map<String, String>> =
        resolveAuthenticatedImage(url)

    /**
     * Resolves a `/pc/api/...` attachment directly against the configured Cloudflare public API
     * origin (`apiUrl` + dual Bearer / CF-Access headers) for automatic Tailscale -> Cloudflare
     * failover during video streaming and chunked file downloads. Returns `null` when the public
     * API is not configured or [pathOrUrl] points to a third-party external host.
     */
    fun resolveCloudflareAttachment(
        pathOrUrl: String,
        snapshot: AppPrefsSnapshot = prefs.current.value,
    ): Pair<String, Map<String, String>>? {
        if (!snapshot.isPublicApiConfigured) return null
        val trimmed = pathOrUrl.trim()
        if (trimmed.isEmpty()) return null
        val apiOrigin = snapshot.apiUrl.trim().trimEnd('/')
        if (apiOrigin.isEmpty()) return null
        val isAbsolute = HTTP_PREFIX.containsMatchIn(trimmed)
        if (isAbsolute) {
            if (isSameOrigin(trimmed, apiOrigin)) {
                return trimmed to buildCloudflareAuthHeaders(snapshot)
            }
            if (snapshot.serverUrl.isNotBlank() && isSameOrigin(trimmed, snapshot.serverUrl)) {
                val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
                val rawPath = uri.rawPath.orEmpty()
                if (!isPcApiPath(rawPath)) return null
                val suffix = if (uri.rawQuery.isNullOrEmpty()) rawPath else "$rawPath?${uri.rawQuery}"
                return "$apiOrigin$suffix" to buildCloudflareAuthHeaders(snapshot)
            }
            return null
        }
        val normalizedPath = if (trimmed.startsWith("/")) trimmed else "/$trimmed"
        if (!isPcApiPath(normalizedPath)) return null
        return "$apiOrigin$normalizedPath" to buildCloudflareAuthHeaders(snapshot)
    }

    suspend inline fun <reified T> getJson(
        pathOrUrl: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        useChatTarget: Boolean = false,
        forceTailscale: Boolean = false,
        firstTailscaleTimeoutMs: Long? = null,
        retryOnTransportError: Boolean = false,
    ): ApiResult<T> = executeJson(
        method = "GET",
        pathOrUrl = pathOrUrl,
        requestBody = null,
        headers = headers,
        timeoutMs = timeoutMs,
        useChatTarget = useChatTarget,
        forceTailscale = forceTailscale,
        firstTailscaleTimeoutMs = firstTailscaleTimeoutMs,
        retryOnTransportError = retryOnTransportError,
    )

    suspend inline fun <reified Req, reified Res> postJson(
        pathOrUrl: String,
        body: Req,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = DEFAULT_POST_TIMEOUT_MS,
        useChatTarget: Boolean = false,
        forceTailscale: Boolean = false,
        firstTailscaleTimeoutMs: Long? = null,
        retryOnTransportError: Boolean = false,
    ): ApiResult<Res> {
        val bodyStr = json.encodeToString(body)
        return executeJson(
            method = "POST",
            pathOrUrl = pathOrUrl,
            requestBody = bodyStr.toRequestBody(JSON_MEDIA_TYPE),
            headers = headers,
            timeoutMs = timeoutMs,
            useChatTarget = useChatTarget,
            forceTailscale = forceTailscale,
            firstTailscaleTimeoutMs = firstTailscaleTimeoutMs,
            retryOnTransportError = retryOnTransportError,
        )
    }

    suspend inline fun <reified Res> postJson(
        pathOrUrl: String,
        bodyJson: String = "{}",
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = DEFAULT_POST_TIMEOUT_MS,
        useChatTarget: Boolean = false,
        forceTailscale: Boolean = false,
        firstTailscaleTimeoutMs: Long? = null,
        retryOnTransportError: Boolean = false,
    ): ApiResult<Res> = executeJson(
        method = "POST",
        pathOrUrl = pathOrUrl,
        requestBody = bodyJson.toRequestBody(JSON_MEDIA_TYPE),
        headers = headers,
        timeoutMs = timeoutMs,
        useChatTarget = useChatTarget,
        forceTailscale = forceTailscale,
        firstTailscaleTimeoutMs = firstTailscaleTimeoutMs,
        retryOnTransportError = retryOnTransportError,
    )

    suspend inline fun <reified Req, reified Res> putJson(
        pathOrUrl: String,
        body: Req,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = DEFAULT_POST_TIMEOUT_MS,
        useChatTarget: Boolean = false,
        forceTailscale: Boolean = false,
    ): ApiResult<Res> {
        val bodyStr = json.encodeToString(body)
        return executeJson(
            method = "PUT",
            pathOrUrl = pathOrUrl,
            requestBody = bodyStr.toRequestBody(JSON_MEDIA_TYPE),
            headers = headers,
            timeoutMs = timeoutMs,
            useChatTarget = useChatTarget,
            forceTailscale = forceTailscale,
        )
    }

    suspend inline fun <reified Req, reified Res> patchJson(
        pathOrUrl: String,
        body: Req,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = DEFAULT_POST_TIMEOUT_MS,
    ): ApiResult<Res> = executeJson(
        method = "PATCH",
        pathOrUrl = pathOrUrl,
        requestBody = json.encodeToString(body).toRequestBody(JSON_MEDIA_TYPE),
        headers = headers,
        timeoutMs = timeoutMs,
        useChatTarget = false,
    )

    suspend inline fun <reified Res> deleteJson(
        pathOrUrl: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = DEFAULT_POST_TIMEOUT_MS,
        useChatTarget: Boolean = false,
        forceTailscale: Boolean = false,
    ): ApiResult<Res> = executeJson(
        method = "DELETE",
        pathOrUrl = pathOrUrl,
        requestBody = null,
        headers = headers,
        timeoutMs = timeoutMs,
        useChatTarget = useChatTarget,
        forceTailscale = forceTailscale,
    )

    suspend inline fun <reified Res> postMultipart(
        pathOrUrl: String,
        body: MultipartBody,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = DEFAULT_UPLOAD_TIMEOUT_MS,
        useChatTarget: Boolean = false,
        forceTailscale: Boolean = false,
        noinline onProgress: ((Long, Long) -> Unit)? = null,
    ): ApiResult<Res> = executeJson(
        method = "POST",
        pathOrUrl = pathOrUrl,
        requestBody = if (onProgress == null) body else ProgressBody(body, onProgress),
        headers = headers,
        timeoutMs = timeoutMs,
        useChatTarget = useChatTarget,
        forceTailscale = forceTailscale,
    )

    suspend fun getBytes(
        pathOrUrl: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = DEFAULT_BYTES_TIMEOUT_MS,
        useChatTarget: Boolean = false,
        forceTailscale: Boolean = false,
    ): ApiResult<ByteArray> {
        val snap = prefs.awaitLoaded()
        val trimmed = pathOrUrl.trim()
        val isAbsolute = HTTP_PREFIX.containsMatchIn(trimmed)
        val effectiveForceTailscale = forceTailscale || (!isAbsolute && isWatchTailscaleOnlyPath(trimmed))
        val useUnifiedTransport = !isAbsolute && !effectiveForceTailscale && (useChatTarget || isPcApiPath(trimmed))

        if (!useUnifiedTransport) {
            val url = if (isAbsolute) trimmed else buildTargetUrl(trimmed, snap.serverUrl)
            val scopedHeaders = if (isAbsolute && snap.isPublicApiConfigured && isSameOrigin(url, snap.apiUrl)) {
                buildCloudflareAuthHeaders(snap)
            } else {
                emptyMap()
            }
            val merged = buildMap {
                put("Accept", "*/*")
                putAll(scopedHeaders)
                putAll(headers)
            }
            val first = executeBytesOnce(url, merged, timeoutMs, isCloudflare = scopedHeaders.isNotEmpty())
            if (isRetryableGetError("GET", first)) {
                if (isTransportError(first)) evictIdleConnections()
                delay(getRetryBackoffMs)
                return executeBytesOnce(url, merged, timeoutMs, isCloudflare = scopedHeaders.isNotEmpty())
            }
            return first
        }

        val target = resolveApiTarget(snap)
        val url = buildTargetUrl(trimmed, target.baseUrl)
        val mergedHeaders = buildMap {
            put("Accept", "*/*")
            putAll(target.headers)
            putAll(headers)
        }
        val first = executeBytesOnce(
            url = url,
            headers = mergedHeaders,
            timeoutMs = timeoutMs,
            isCloudflare = target.transport == ApiTransport.CLOUDFLARE,
        )
        if (first is ApiResult.Success && target.transport == ApiTransport.TAILSCALE) {
            transportManager.markTailscaleReachable()
            return first
        }
        if (first is ApiResult.Error &&
            first.statusCode == 0 &&
            target.transport == ApiTransport.TAILSCALE &&
            snap.isPublicApiConfigured
        ) {
            evictIdleConnections()
            transportManager.reportTailscaleFailure()
            val cfUrl = buildTargetUrl(trimmed, snap.apiUrl)
            val cfHeaders = buildMap {
                put("Accept", "*/*")
                putAll(buildCloudflareAuthHeaders(snap))
                putAll(headers)
            }
            val cfFirst = executeBytesOnce(cfUrl, cfHeaders, timeoutMs, isCloudflare = true)
            if (isRetryableGetError("GET", cfFirst)) {
                if (isTransportError(cfFirst)) evictIdleConnections()
                delay(getRetryBackoffMs)
                return executeBytesOnce(cfUrl, cfHeaders, timeoutMs, isCloudflare = true)
            }
            return cfFirst
        }
        if (isRetryableGetError("GET", first)) {
            if (isTransportError(first)) evictIdleConnections()
            delay(getRetryBackoffMs)
            return executeBytesOnce(
                url = url,
                headers = mergedHeaders,
                timeoutMs = timeoutMs,
                isCloudflare = target.transport == ApiTransport.CLOUDFLARE,
            )
        }
        return first
    }

    @PublishedApi
    internal suspend inline fun <reified T> executeJson(
        method: String,
        pathOrUrl: String,
        requestBody: RequestBody?,
        headers: Map<String, String>,
        timeoutMs: Long,
        useChatTarget: Boolean,
        forceTailscale: Boolean = false,
        firstTailscaleTimeoutMs: Long? = null,
        retryOnTransportError: Boolean = false,
    ): ApiResult<T> {
        return when (
            val raw = executeRaw(
                method = method,
                pathOrUrl = pathOrUrl,
                requestBody = requestBody,
                headers = headers,
                timeoutMs = timeoutMs,
                useChatTarget = useChatTarget,
                forceTailscale = forceTailscale,
                firstTailscaleTimeoutMs = firstTailscaleTimeoutMs,
                retryOnTransportError = retryOnTransportError,
            )
        ) {
            is ApiResult.Error -> raw
            is ApiResult.Success -> {
                if (T::class == Unit::class) {
                    @Suppress("UNCHECKED_CAST")
                    return ApiResult.Success(Unit as T, raw.statusCode)
                }
                if (T::class == String::class) {
                    @Suppress("UNCHECKED_CAST")
                    return ApiResult.Success(raw.data as T, raw.statusCode)
                }
                try {
                    val decoded = json.decodeFromString<T>(raw.data)
                    ApiResult.Success(decoded, raw.statusCode)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ApiResult.Error(
                        statusCode = raw.statusCode,
                        message = "Invalid JSON response: ${e.message ?: e::class.simpleName}",
                        rawBody = raw.data,
                        cause = e,
                    )
                }
            }
        }
    }

    suspend fun executeRaw(
        method: String,
        pathOrUrl: String,
        requestBody: RequestBody? = null,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = DEFAULT_POST_TIMEOUT_MS,
        useChatTarget: Boolean = false,
        forceTailscale: Boolean = false,
        firstTailscaleTimeoutMs: Long? = null,
        retryOnTransportError: Boolean = false,
    ): ApiResult<String> {
        val snap = prefs.awaitLoaded()
        val trimmed = pathOrUrl.trim()
        val isAbsolute = HTTP_PREFIX.containsMatchIn(trimmed)
        val effectiveForceTailscale = forceTailscale || (!isAbsolute && isWatchTailscaleOnlyPath(trimmed))
        val useUnifiedTransport = !isAbsolute && !effectiveForceTailscale && (useChatTarget || isPcApiPath(trimmed))

        if (!useUnifiedTransport) {
            val url = if (isAbsolute) trimmed else buildTargetUrl(trimmed, snap.serverUrl)
            val scopedHeaders = if (isAbsolute && snap.isPublicApiConfigured && isSameOrigin(url, snap.apiUrl)) {
                buildCloudflareAuthHeaders(snap)
            } else {
                emptyMap()
            }
            val merged = buildMap {
                put("Accept", "application/json")
                putAll(scopedHeaders)
                putAll(headers)
            }
            val first = executeStringOnce(
                method = method,
                url = url,
                requestBody = requestBody,
                headers = merged,
                timeoutMs = timeoutMs,
                isCloudflare = scopedHeaders.isNotEmpty(),
            )
            val shouldRetry = isRetryableGetError(method, first) ||
                (retryOnTransportError && isTransportError(first))
            val result = if (shouldRetry) {
                if (isTransportError(first)) evictIdleConnections()
                delay(getRetryBackoffMs)
                executeStringOnce(
                    method = method,
                    url = url,
                    requestBody = requestBody,
                    headers = merged,
                    timeoutMs = timeoutMs,
                    isCloudflare = scopedHeaders.isNotEmpty(),
                )
            } else {
                first
            }
            if (effectiveForceTailscale && result is ApiResult.Success) {
                transportManager.markTailscaleReachable()
            }
            return result
        }

        val target = resolveApiTarget(snap)
        val url = buildTargetUrl(trimmed, target.baseUrl)
        val mergedHeaders = buildMap {
            put("Accept", "application/json")
            putAll(target.headers)
            putAll(headers)
        }
        val firstAttemptTimeoutMs = if (
            target.transport == ApiTransport.TAILSCALE &&
            firstTailscaleTimeoutMs != null &&
            firstTailscaleTimeoutMs > 0L
        ) {
            minOf(timeoutMs, firstTailscaleTimeoutMs)
        } else {
            timeoutMs
        }
        val firstConnectTimeoutMs = if (
            target.transport == ApiTransport.TAILSCALE &&
            (snap.isPublicApiConfigured || (firstTailscaleTimeoutMs != null && firstTailscaleTimeoutMs > 0L))
        ) {
            minOf(firstAttemptTimeoutMs, OPTIMISTIC_TAILSCALE_CONNECT_TIMEOUT_MS)
        } else {
            null
        }
        val first = executeStringOnce(
            method = method,
            url = url,
            requestBody = requestBody,
            headers = mergedHeaders,
            timeoutMs = firstAttemptTimeoutMs,
            isCloudflare = target.transport == ApiTransport.CLOUDFLARE,
            connectTimeoutMs = firstConnectTimeoutMs,
        )
        // If Tailscale failed with a network/connection error, evict stale pooled sockets,
        // report the failure, and immediately fail over to Cloudflare.
        if (first is ApiResult.Success && target.transport == ApiTransport.TAILSCALE) {
            transportManager.markTailscaleReachable()
            return first
        }
        if (isTransportError(first) &&
            target.transport == ApiTransport.TAILSCALE &&
            snap.isPublicApiConfigured
        ) {
            evictIdleConnections()
            transportManager.reportTailscaleFailure()
            val cfUrl = buildTargetUrl(trimmed, snap.apiUrl)
            val cfHeaders = buildMap {
                put("Accept", "application/json")
                putAll(buildCloudflareAuthHeaders(snap))
                putAll(headers)
            }
            val cfFirst = executeStringOnce(
                method = method,
                url = cfUrl,
                requestBody = requestBody,
                headers = cfHeaders,
                timeoutMs = timeoutMs,
                isCloudflare = true,
            )
            val shouldRetryCf = isRetryableGetError(method, cfFirst) ||
                (retryOnTransportError && isTransportError(cfFirst))
            if (shouldRetryCf) {
                if (isTransportError(cfFirst)) evictIdleConnections()
                delay(getRetryBackoffMs)
                return executeStringOnce(
                    method = method,
                    url = cfUrl,
                    requestBody = requestBody,
                    headers = cfHeaders,
                    timeoutMs = timeoutMs,
                    isCloudflare = true,
                )
            }
            return cfFirst
        }
        val shouldRetrySame = isRetryableGetError(method, first) ||
            (retryOnTransportError && isTransportError(first))
        if (shouldRetrySame) {
            if (isTransportError(first)) evictIdleConnections()
            delay(getRetryBackoffMs)
            val retried = executeStringOnce(
                method = method,
                url = url,
                requestBody = requestBody,
                headers = mergedHeaders,
                timeoutMs = timeoutMs,
                isCloudflare = target.transport == ApiTransport.CLOUDFLARE,
            )
            if (retried is ApiResult.Success && target.transport == ApiTransport.TAILSCALE) {
                transportManager.markTailscaleReachable()
            }
            return retried
        }
        return first
    }

    /**
     * Tests `GET <apiUrl>/pc/api/info` directly with explicit credentials (without mutating
     * saved prefs or sending headers to any other origin). Returns `(ApiResult<String>, latencyMs)`.
     */
    suspend fun testDirectPublicApi(
        apiUrl: String,
        apiToken: String,
        cfAccessClientId: String,
        cfAccessClientSecret: String,
        timeoutMs: Long = 10_000L,
    ): Pair<ApiResult<String>, Long> {
        val cleanUrl = AppPrefs.normalizeApiUrl(apiUrl)
        val headers = buildMap {
            put("Accept", "application/json")
            val tok = apiToken.trim()
            if (tok.isNotEmpty()) put("Authorization", "Bearer $tok")
            val cfId = cfAccessClientId.trim()
            if (cfId.isNotEmpty()) put("CF-Access-Client-Id", cfId)
            val cfSecret = cfAccessClientSecret.trim()
            if (cfSecret.isNotEmpty()) put("CF-Access-Client-Secret", cfSecret)
        }
        val startMs = System.currentTimeMillis()
        val result = executeStringOnce(
            method = "GET",
            url = "$cleanUrl/pc/api/info",
            requestBody = null,
            headers = headers,
            timeoutMs = timeoutMs,
            isCloudflare = true,
        )
        val elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
        return result to elapsedMs
    }

    /**
     * Cold Flow of Server-Sent Events from [url] (absolute or relative path).
     * Automatically reconnects on transport switches and with exponential backoff until cancelled.
     */
    fun sseFlow(
        url: String,
        headers: Map<String, String> = emptyMap(),
        useChatTarget: Boolean = false,
        autoReconnect: Boolean = true,
        initialRetryMs: Long = 1_500L,
        maxRetryMs: Long = 30_000L,
    ): Flow<SseEvent> = sseStatusFlow(
        url = url,
        headers = headers,
        useChatTarget = useChatTarget,
        autoReconnect = autoReconnect,
        initialRetryMs = initialRetryMs,
        maxRetryMs = maxRetryMs,
    ).filterIsInstance<SseMessage.Event>().map { it.event }

    /**
     * Ref-counted shared SSE event flow for topics observed simultaneously by multiple screens
     * (e.g. `/pc/api/stream?topics=syncplay` shared by Watch and TV Remote). Keeps at most one
     * underlying HTTP SSE socket open and tears it down automatically after the last collector stops.
     */
    fun sharedSseEventFlow(
        url: String,
        initialRetryMs: Long = 1_500L,
        maxRetryMs: Long = 20_000L,
    ): SharedFlow<SseEvent> = sharedSseEventFlows.computeIfAbsent(url) { key ->
        sseFlow(
            url = key,
            initialRetryMs = initialRetryMs,
            maxRetryMs = maxRetryMs,
        ).shareIn(
            scope = sharedSseScope,
            started = SharingStarted.WhileSubscribed(
                stopTimeoutMillis = 1_500L,
                replayExpirationMillis = 0L,
            ),
            replay = 1,
        )
    }

    /**
     * Cold Flow emitting connection lifecycle ([SseMessage.Connected], [SseMessage.Reconnecting])
     * alongside parsed [SseMessage.Event] items. Reconnects immediately when [activeTransport] switches.
     */
    fun sseStatusFlow(
        url: String,
        headers: Map<String, String> = emptyMap(),
        useChatTarget: Boolean = false,
        autoReconnect: Boolean = true,
        initialRetryMs: Long = 1_500L,
        maxRetryMs: Long = 30_000L,
    ): Flow<SseMessage> = callbackFlow {
        val factory = EventSources.createFactory(sseOkHttpClient)
        var currentSource: EventSource? = null
        var currentStreamEnded: CompletableDeferred<SseEndReason>? = null
        var activeOpenedTransport: ApiTransport? = null

        val transportWatcher = launch(Dispatchers.IO) {
            activeTransport.drop(1).collect { newTransport ->
                if (activeOpenedTransport != null && newTransport != activeOpenedTransport) {
                    currentStreamEnded?.complete(SseEndReason.TransportSwitched)
                    currentSource?.cancel()
                }
            }
        }

        val runner = launch(Dispatchers.IO) {
            var attempt = 0
            var retryDelay = initialRetryMs.coerceAtLeast(250L)

            while (currentCoroutineContext().isActive) {
                val snap = prefs.awaitLoaded()
                val trimmed = url.trim()
                val isAbsolute = HTTP_PREFIX.containsMatchIn(trimmed)
                val target = if (!isAbsolute && (useChatTarget || isPcApiPath(trimmed))) {
                    resolveApiTarget(snap)
                } else {
                    null
                }
                val resolvedUrl = if (isAbsolute) {
                    trimmed
                } else {
                    buildTargetUrl(trimmed, target?.baseUrl ?: snap.serverUrl)
                }
                activeOpenedTransport = target?.transport

                val reqBuilder = Request.Builder()
                    .url(resolvedUrl)
                    .header("Accept", "text/event-stream")
                    .header("Cache-Control", "no-cache")
                    .header("User-Agent", USER_AGENT)
                if (target != null) {
                    target.headers.forEach { (k, v) -> reqBuilder.header(k, v) }
                } else if (isAbsolute && snap.isPublicApiConfigured && isSameOrigin(resolvedUrl, snap.apiUrl)) {
                    buildCloudflareAuthHeaders(snap).forEach { (k, v) -> reqBuilder.header(k, v) }
                }
                headers.forEach { (k, v) -> reqBuilder.header(k, v) }

                val streamEnded = CompletableDeferred<SseEndReason>()
                currentStreamEnded = streamEnded

                val listener = object : EventSourceListener() {
                    override fun onOpen(eventSource: EventSource, response: Response) {
                        attempt = 0
                        retryDelay = initialRetryMs.coerceAtLeast(250L)
                        trySend(SseMessage.Connected)
                    }

                    override fun onEvent(
                        eventSource: EventSource,
                        id: String?,
                        type: String?,
                        data: String,
                    ) {
                        trySend(
                            SseMessage.Event(
                                SseEvent(
                                    id = id,
                                    event = type ?: "message",
                                    data = data,
                                ),
                            ),
                        )
                    }

                    override fun onClosed(eventSource: EventSource) {
                        streamEnded.complete(SseEndReason.Closed)
                    }

                    override fun onFailure(
                        eventSource: EventSource,
                        t: Throwable?,
                        response: Response?,
                    ) {
                        val isTransportError = response == null
                        if (isTransportError &&
                            target?.transport == ApiTransport.TAILSCALE &&
                            snap.isPublicApiConfigured
                        ) {
                            evictIdleConnections()
                            transportManager.reportTailscaleFailure()
                            streamEnded.complete(SseEndReason.TransportSwitched)
                            return
                        }
                        val reason = t?.message ?: response?.let { "HTTP ${it.code}" }
                        streamEnded.complete(SseEndReason.Failed(reason))
                    }
                }

                val source = factory.newEventSource(reqBuilder.build(), listener)
                currentSource = source

                val endReason = try {
                    streamEnded.await()
                } finally {
                    source.cancel()
                    if (currentSource === source) currentSource = null
                    if (currentStreamEnded === streamEnded) currentStreamEnded = null
                }

                if (!autoReconnect || !currentCoroutineContext().isActive) {
                    break
                }

                if (endReason == SseEndReason.TransportSwitched) {
                    attempt = 0
                    retryDelay = initialRetryMs.coerceAtLeast(250L)
                    continue
                }

                val failureReason = (endReason as? SseEndReason.Failed)?.reason
                attempt += 1
                trySend(SseMessage.Reconnecting(attempt = attempt, delayMs = retryDelay, error = failureReason))
                delay(retryDelay)
                retryDelay = (retryDelay * 2).coerceAtMost(maxRetryMs)
            }
            close()
        }

        awaitClose {
            transportWatcher.cancel()
            currentSource?.cancel()
            runner.cancel()
        }
    }

    private sealed interface SseEndReason {
        data object Closed : SseEndReason
        data object TransportSwitched : SseEndReason
        data class Failed(val reason: String?) : SseEndReason
    }

    private suspend fun executeStringOnce(
        method: String,
        url: String,
        requestBody: RequestBody?,
        headers: Map<String, String>,
        timeoutMs: Long,
        isCloudflare: Boolean,
        connectTimeoutMs: Long? = null,
    ): ApiResult<String> = withContext(Dispatchers.IO) {
        val request = buildRequest(method, url, requestBody, headers)
        val client = clientWithTimeout(timeoutMs, connectTimeoutMs)
        try {
            client.newCall(request).await().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val message = extractErrorMessage(text) ?: "HTTP ${response.code}"
                    ApiResult.Error(
                        statusCode = response.code,
                        message = message,
                        rawBody = text,
                    )
                } else {
                    ApiResult.Success(data = text, statusCode = response.code)
                }
            }
        } catch (e: SocketTimeoutException) {
            currentCoroutineContext().ensureActive()
            ApiResult.Error(
                statusCode = 0,
                message = if (isCloudflare) "Public API timed out." else "Timed out. Is Tailscale connected?",
                cause = e,
            )
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            ApiResult.Error(
                statusCode = 0,
                message = if (isCloudflare) {
                    "Can't reach public API (${e.message ?: e::class.simpleName})"
                } else {
                    "Can't reach the laptop. Is Tailscale connected? (${e.message ?: e::class.simpleName})"
                },
                cause = e,
            )
        }
    }

    private suspend fun executeBytesOnce(
        url: String,
        headers: Map<String, String>,
        timeoutMs: Long,
        isCloudflare: Boolean,
    ): ApiResult<ByteArray> = withContext(Dispatchers.IO) {
        val request = buildRequest("GET", url, null, headers)
        val client = clientWithTimeout(timeoutMs)
        try {
            client.newCall(request).await().use { response ->
                if (!response.isSuccessful) {
                    val errText = response.body?.string()
                    val message = extractErrorMessage(errText) ?: "HTTP ${response.code}"
                    ApiResult.Error(
                        statusCode = response.code,
                        message = message,
                        rawBody = errText,
                    )
                } else {
                    val bytes = response.body?.bytes() ?: ByteArray(0)
                    ApiResult.Success(data = bytes, statusCode = response.code)
                }
            }
        } catch (e: SocketTimeoutException) {
            currentCoroutineContext().ensureActive()
            ApiResult.Error(
                statusCode = 0,
                message = if (isCloudflare) "Public API timed out." else "Timed out. Is Tailscale connected?",
                cause = e,
            )
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            ApiResult.Error(
                statusCode = 0,
                message = if (isCloudflare) {
                    "Can't reach public API (${e.message ?: e::class.simpleName})"
                } else {
                    "Can't reach the laptop. Is Tailscale connected? (${e.message ?: e::class.simpleName})"
                },
                cause = e,
            )
        }
    }

    private fun buildRequest(
        method: String,
        url: String,
        requestBody: RequestBody?,
        headers: Map<String, String>,
    ): Request {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
        headers.forEach { (k, v) -> builder.header(k, v) }
        when (method.uppercase()) {
            "GET" -> builder.get()
            "DELETE" -> if (requestBody != null) builder.delete(requestBody) else builder.delete()
            "POST" -> builder.post(requestBody ?: "{}".toRequestBody(JSON_MEDIA_TYPE))
            "PUT" -> builder.put(requestBody ?: "{}".toRequestBody(JSON_MEDIA_TYPE))
            else -> builder.method(method.uppercase(), requestBody)
        }
        return builder.build()
    }

    private fun clientWithTimeout(timeoutMs: Long, connectTimeoutMs: Long? = null): OkHttpClient {
        if (timeoutMs <= 0L && connectTimeoutMs == null) return okHttpClient
        return timeoutClients.computeIfAbsent(timeoutMs to connectTimeoutMs) { (ms, connMs) ->
            val builder = okHttpClient.newBuilder()
            if (ms > 0L) {
                builder
                    .callTimeout(ms, TimeUnit.MILLISECONDS)
                    .readTimeout(ms, TimeUnit.MILLISECONDS)
                    .writeTimeout(ms, TimeUnit.MILLISECONDS)
            }
            if (connMs != null && connMs > 0L) {
                builder.connectTimeout(connMs, TimeUnit.MILLISECONDS)
            }
            builder.build()
        }
    }

    private fun extractErrorMessage(rawBody: String?): String? {
        if (rawBody.isNullOrBlank()) return null
        return runCatching {
            val obj = json.parseToJsonElement(rawBody) as? JsonObject ?: return null
            obj["error"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: obj["message"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!cont.isCancelled) {
                        cont.resumeWithException(e)
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    cont.resume(response)
                }
            },
        )
    }

    companion object {
        const val USER_AGENT = "PCControl-Android"

        @OptIn(ExperimentalSerializationApi::class)
        val DefaultJson: Json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
            explicitNulls = false
        }

        const val DEFAULT_TIMEOUT_MS = 15_000L
        const val DEFAULT_POST_TIMEOUT_MS = 15_000L
        const val DEFAULT_BYTES_TIMEOUT_MS = 20_000L
        const val DEFAULT_UPLOAD_TIMEOUT_MS = 60_000L
        const val GET_RETRY_BACKOFF_MS = 400L
        const val OPTIMISTIC_TAILSCALE_CONNECT_TIMEOUT_MS = 1_200L

        fun createDefaultOkHttpClient(
            prefs: AppPrefs,
            cacheDir: File? = null,
        ): OkHttpClient {
            val builder = OkHttpClient.Builder()
                .connectionPool(ConnectionPool(12, 5, TimeUnit.MINUTES))
                .dispatcher(
                    Dispatcher().apply {
                        maxRequests = 64
                        maxRequestsPerHost = 20
                    },
                )
                .addInterceptor { chain ->
                    val original = chain.request()
                    val reqBuilder = original.newBuilder()
                    if (original.header("User-Agent").isNullOrBlank()) {
                        reqBuilder.header("User-Agent", USER_AGENT)
                    }
                    val snap = prefs.current.value
                    val urlStr = original.url.toString()
                    if (snap.apiUrl.isNotBlank() && isSameOrigin(urlStr, snap.apiUrl)) {
                        buildCloudflareAuthHeaders(snap).forEach { (k, v) ->
                            if (original.header(k) == null) {
                                reqBuilder.header(k, v)
                            }
                        }
                    } else if (snap.userToken.isNotBlank() && snap.serverUrl.isNotBlank() && isSameOrigin(urlStr, snap.serverUrl)) {
                        if (original.header("Authorization") == null) {
                            reqBuilder.header("Authorization", "Bearer ${snap.userToken.trim()}")
                        }
                    }
                    chain.proceed(reqBuilder.build())
                }
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .pingInterval(25, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
            if (cacheDir != null) {
                runCatching {
                    builder.cache(Cache(File(cacheDir, "http_cache"), HTTP_CACHE_MAX_BYTES))
                }
            }
            return builder.build()
        }

        private const val HTTP_CACHE_MAX_BYTES = 15L * 1024L * 1024L

        internal fun isTransportError(result: ApiResult<*>): Boolean =
            result is ApiResult.Error && result.statusCode == 0

        internal fun isRetryableGetError(method: String, result: ApiResult<*>): Boolean {
            if (!method.equals("GET", ignoreCase = true)) return false
            if (result !is ApiResult.Error) return false
            return result.statusCode == 0 ||
                result.statusCode == 502 ||
                result.statusCode == 503 ||
                result.statusCode == 504
        }

        @PublishedApi
        internal val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val HTTP_PREFIX = Regex("^https?://", RegexOption.IGNORE_CASE)

        internal fun isPcApiPath(path: String): Boolean {
            val normalized = if (path.startsWith("/")) path else "/$path"
            return normalized == "/pc/api" || normalized.startsWith("/pc/api/")
        }

        internal fun isWatchTailscaleOnlyPath(path: String): Boolean {
            val withoutQuery = path.substringBefore('?')
            val normalized = if (withoutQuery.startsWith("/")) withoutQuery else "/$withoutQuery"
            if (normalized == "/pc/api/watch/subtitles/search" ||
                normalized == "/pc/api/watch/subtitles/download" ||
                normalized == "/pc/api/watch/subtitles/offset"
            ) {
                return false
            }
            return normalized == "/pc/api/watch/playback-info" ||
                normalized == "/pc/api/watch/download-info" ||
                normalized == "/pc/api/watch/transcode" ||
                normalized.startsWith("/pc/api/watch/transcode/") ||
                normalized == "/pc/api/watch/stream" ||
                normalized.startsWith("/pc/api/watch/stream/") ||
                normalized == "/pc/api/watch/download" ||
                normalized.startsWith("/pc/api/watch/download/") ||
                normalized == "/pc/api/watch/syncplay/session" ||
                normalized == "/pc/api/watch/subtitles" ||
                normalized.startsWith("/pc/api/watch/subtitles/") ||
                normalized == "/pc/api/watch/trickplay" ||
                normalized.startsWith("/pc/api/watch/trickplay/")
        }

        internal fun buildTargetUrl(pathOrUrl: String, origin: String): String {
            val trimmed = pathOrUrl.trim()
            if (HTTP_PREFIX.containsMatchIn(trimmed)) return trimmed
            val cleanOrigin = origin.trim().trimEnd('/')
            val normalizedPath = if (trimmed.startsWith("/")) trimmed else "/$trimmed"
            return "$cleanOrigin$normalizedPath"
        }

        fun buildCloudflareAuthHeaders(snapshot: AppPrefsSnapshot): Map<String, String> =
            buildCloudflareAuthHeaders(
                apiToken = snapshot.activeBearerToken,
                cfAccessClientId = snapshot.cfAccessClientId,
                cfAccessClientSecret = snapshot.cfAccessClientSecret,
            )

        fun buildCloudflareAuthHeaders(
            apiToken: String,
            cfAccessClientId: String,
            cfAccessClientSecret: String,
        ): Map<String, String> = buildMap {
            val token = apiToken.trim()
            if (token.isNotEmpty()) {
                put("Authorization", "Bearer $token")
            }
            val cfId = cfAccessClientId.trim()
            if (cfId.isNotEmpty()) {
                put("CF-Access-Client-Id", cfId)
            }
            val cfSecret = cfAccessClientSecret.trim()
            if (cfSecret.isNotEmpty()) {
                put("CF-Access-Client-Secret", cfSecret)
            }
        }

        /**
         * Strict origin equality check (scheme + lowercase host + effective port) to guarantee
         * Cloudflare Access and API Bearer credentials are never leaked to Tailscale or third parties.
         */
        fun isSameOrigin(url: String, origin: String): Boolean {
            val cleanOrigin = origin.trim().trimEnd('/')
            if (cleanOrigin.isEmpty()) return false
            val targetUri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
            val originUri = runCatching { URI(cleanOrigin) }.getOrNull() ?: return false
            val tScheme = targetUri.scheme?.lowercase() ?: return false
            val oScheme = originUri.scheme?.lowercase() ?: return false
            val tHost = targetUri.host?.lowercase() ?: return false
            val oHost = originUri.host?.lowercase() ?: return false
            if (tScheme != oScheme || tHost != oHost) return false
            return effectivePort(tScheme, targetUri.port) == effectivePort(oScheme, originUri.port)
        }

        private fun effectivePort(scheme: String, port: Int): Int = when {
            port > 0 -> port
            scheme == "https" -> 443
            scheme == "http" -> 80
            else -> -1
        }

        fun resolveChatTarget(
            defaultBaseUrl: String,
            customChatUrl: String,
            chatToken: String,
        ): ResolvedChatTarget {
            val cleanCustom = AppPrefs.normalizeChatUrl(customChatUrl)
            val cleanToken = chatToken.trim()
            if (cleanCustom.isNotEmpty()) {
                val headers = if (cleanToken.isNotEmpty()) {
                    mapOf("Authorization" to "Bearer $cleanToken")
                } else {
                    emptyMap()
                }
                return ResolvedChatTarget(baseUrl = cleanCustom, headers = headers, isCustom = true)
            }
            return ResolvedChatTarget(
                baseUrl = defaultBaseUrl.trim().trimEnd('/'),
                headers = emptyMap(),
                isCustom = false,
            )
        }

        fun resolveChatAttachmentSource(
            url: String,
            target: ResolvedChatTarget,
        ): Pair<String, Map<String, String>> {
            val trimmed = url.trim()
            val isAbsolute = HTTP_PREFIX.containsMatchIn(trimmed)
            val resolved = if (isAbsolute) {
                trimmed
            } else {
                val path = if (trimmed.startsWith("/")) trimmed else "/$trimmed"
                "${target.baseUrl}$path"
            }
            if (target.headers.isEmpty()) return resolved to emptyMap()
            if (!isAbsolute) return resolved to target.headers
            return if (isSameOrigin(resolved, target.baseUrl)) resolved to target.headers else resolved to emptyMap()
        }
    }
}

// Keep the multipart boundary and Content-Length intact. A transport retry starts a new count.
@PublishedApi
internal class ProgressBody(
    private val body: MultipartBody,
    private val progress: (Long, Long) -> Unit,
) : RequestBody() {
    override fun contentType() = body.contentType()
    override fun contentLength() = body.contentLength()

    override fun writeTo(sink: BufferedSink) {
        val total = contentLength()
        val counting = object : ForwardingSink(sink) {
            var sent = 0L
            override fun write(source: Buffer, byteCount: Long) {
                super.write(source, byteCount)
                sent += byteCount
                progress(sent, total)
            }
        }.buffer()
        body.writeTo(counting)
        counting.flush()
    }
}
