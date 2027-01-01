package com.neekhar.pccontrol.core.network

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.neekhar.pccontrol.core.storage.AppPrefs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Cache
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class PcApiClientTest {

    @Test
    fun multipartProgressKeepsBoundaryAndLengthAndRestartsForRetry() {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", "a.jpg", ByteArray(25_000).toRequestBody("image/jpeg".toMediaType()))
            .addFormDataPart("file", "b.jpg", ByteArray(1024).toRequestBody("image/jpeg".toMediaType()))
            .build()
        val expected = Buffer().also { body.writeTo(it) }
        val progress = mutableListOf<Long>()
        val tracked = ProgressBody(body) { sent, total ->
            assertEquals(expected.size, total)
            progress.add(sent)
        }
        assertEquals(body.contentType(), tracked.contentType())
        assertEquals(expected.size, tracked.contentLength())
        repeat(2) {
            progress.clear()
            val actual = Buffer().also { tracked.writeTo(it) }
            assertEquals(expected, actual)
            assertEquals(expected.size, progress.last())
            assertTrue(progress.zipWithNext().all { (a, b) -> a < b })
        }
    }


    private class FakePreferencesDataStore(
        private val initialGate: CompletableDeferred<Preferences>? = null,
        initial: Preferences = emptyPreferences(),
    ) : DataStore<Preferences> {
        private val state = MutableStateFlow(initial)

        override val data: Flow<Preferences> = flow {
            if (initialGate != null) {
                state.value = initialGate.await()
            }
            state.collect { emit(it) }
        }

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val updated = transform(state.value)
            state.value = updated
            return updated
        }
    }

    private fun jsonResponse(chain: Interceptor.Chain, code: Int, body: String): Response =
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

    @Test
    fun normalizesServerAndChatUrls() {
        assertEquals(
            AppPrefs.DEFAULT_SERVER_URL,
            AppPrefs.normalizeServerUrl("   "),
        )
        assertEquals(
            "https://my-host.ts.net",
            AppPrefs.normalizeServerUrl(" https://my-host.ts.net/// "),
        )
        assertEquals(
            "https://api.neekhar.dev",
            AppPrefs.normalizeApiUrl("https://api.neekhar.dev/pc/api/info"),
        )
        assertEquals(
            "https://api.neekhar.dev",
            AppPrefs.normalizeApiUrl("   "),
        )
        assertEquals(
            "https://api.neekhar.dev",
            AppPrefs.normalizeChatUrl("https://api.neekhar.dev/pc/api/chat/messages"),
        )
        assertEquals(
            "https://api.neekhar.dev",
            AppPrefs.normalizeChatUrl("https://api.neekhar.dev///"),
        )
        assertEquals("", AppPrefs.normalizeChatUrl("  "))
    }

    @Test
    fun resolvesChatTargetAndAttachmentAuthScoping() {
        val defaultTarget = PcApiClient.resolveChatTarget(
            defaultBaseUrl = "https://hp.ts.net/",
            customChatUrl = "",
            chatToken = "ignored-when-tailnet",
        )
        assertEquals("https://hp.ts.net", defaultTarget.baseUrl)
        assertTrue(defaultTarget.headers.isEmpty())
        assertFalse(defaultTarget.isCustom)

        val customTarget = PcApiClient.resolveChatTarget(
            defaultBaseUrl = "https://hp.ts.net",
            customChatUrl = "https://api.neekhar.dev/pc/api/chat",
            chatToken = "secret-tok",
        )
        assertEquals("https://api.neekhar.dev", customTarget.baseUrl)
        assertEquals(mapOf("Authorization" to "Bearer secret-tok"), customTarget.headers)
        assertTrue(customTarget.isCustom)

        // Relative attachment gets chat origin + auth header
        val (relUrl, relHeaders) = PcApiClient.resolveChatAttachmentSource(
            url = "/pc/api/chat/file/abc",
            target = customTarget,
        )
        assertEquals("https://api.neekhar.dev/pc/api/chat/file/abc", relUrl)
        assertEquals(mapOf("Authorization" to "Bearer secret-tok"), relHeaders)

        // Third-party absolute URL does NOT receive bearer token
        val (extUrl, extHeaders) = PcApiClient.resolveChatAttachmentSource(
            url = "https://cdn.example.com/pic.png",
            target = customTarget,
        )
        assertEquals("https://cdn.example.com/pic.png", extUrl)
        assertTrue(extHeaders.isEmpty())

        // Strict origin check prevents prefix spoofing
        assertTrue(PcApiClient.isSameOrigin("https://api.neekhar.dev/pc/api/info", "https://api.neekhar.dev"))
        assertFalse(PcApiClient.isSameOrigin("https://api.neekhar.dev.evil.com/pc/api/info", "https://api.neekhar.dev"))
        assertFalse(PcApiClient.isSameOrigin("https://hp.ts.net/pc/api/info", "https://api.neekhar.dev"))
    }

    @Test
    fun apiResultHelpersWorkAsExpected() {
        val ok: ApiResult<Int> = ApiResult.Success(21, statusCode = 200)
        assertTrue(ok.isSuccess)
        assertFalse(ok.isError)
        assertEquals(42, ok.map { it * 2 }.getOrNull())
        assertNull(ok.errorOrNull())

        val err: ApiResult<Int> = ApiResult.Error(statusCode = 502, message = "Bad Gateway")
        assertTrue(err.isError)
        assertNull(err.getOrNull())
        assertEquals(502, err.errorOrNull()?.statusCode)
    }

    @Test
    fun executeRaw_awaitsAppPrefsBeforeFiringRequest() = runBlocking {
        val gate = CompletableDeferred<Preferences>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val prefs = AppPrefs(
                dataStore = FakePreferencesDataStore(initialGate = gate),
                scope = scope,
            )
            val seenUrl = AtomicReference<String?>(null)
            val okHttp = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    seenUrl.set(chain.request().url.toString())
                    jsonResponse(chain, 200, """{"ok":true}""")
                }
                .build()
            val client = PcApiClient(prefs = prefs, okHttpClient = okHttp, getRetryBackoffMs = 0L)

            val req = async { client.executeRaw("GET", "/pc/api/info") }
            delay(50L)
            assertNull("Request must not fire before AppPrefs finishes loading", seenUrl.get())

            gate.complete(
                preferencesOf(
                    stringPreferencesKey("server_url") to "https://loaded-host.ts.net",
                ),
            )

            val res = withTimeout(5_000L) { req.await() }
            assertTrue(res is ApiResult.Success)
            assertEquals("https://loaded-host.ts.net/pc/api/info", seenUrl.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun getJson_retriesOnceOnTransientIoExceptionAndSucceeds() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val prefs = AppPrefs(
                dataStore = FakePreferencesDataStore(
                    initial = preferencesOf(stringPreferencesKey("server_url") to "https://host.ts.net"),
                ),
                scope = scope,
            )
            val attempts = AtomicInteger(0)
            val okHttp = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    if (attempts.incrementAndGet() == 1) {
                        throw IOException("stale keep-alive socket")
                    }
                    jsonResponse(chain, 200, """{"ok":true}""")
                }
                .build()
            val client = PcApiClient(prefs = prefs, okHttpClient = okHttp, getRetryBackoffMs = 0L)

            val res = withTimeout(5_000L) { client.getJson<Map<String, Boolean>>("/pc/api/info") }
            assertTrue(res is ApiResult.Success)
            assertEquals(true, (res as ApiResult.Success).data["ok"])
            assertEquals(2, attempts.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun getJson_retriesOnceOnTransient503AndSucceeds() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val prefs = AppPrefs(
                dataStore = FakePreferencesDataStore(
                    initial = preferencesOf(stringPreferencesKey("server_url") to "https://host.ts.net"),
                ),
                scope = scope,
            )
            val attempts = AtomicInteger(0)
            val okHttp = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    if (attempts.incrementAndGet() == 1) {
                        jsonResponse(chain, 503, """{"error":"upstream warming up"}""")
                    } else {
                        jsonResponse(chain, 200, """{"ok":true}""")
                    }
                }
                .build()
            val client = PcApiClient(prefs = prefs, okHttpClient = okHttp, getRetryBackoffMs = 0L)

            val res = withTimeout(5_000L) { client.getJson<Map<String, Boolean>>("/pc/api/seerr/requests") }
            assertTrue(res is ApiResult.Success)
            assertEquals(2, attempts.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun getJson_doesNotRetryOnClient404() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val prefs = AppPrefs(
                dataStore = FakePreferencesDataStore(
                    initial = preferencesOf(stringPreferencesKey("server_url") to "https://host.ts.net"),
                ),
                scope = scope,
            )
            val attempts = AtomicInteger(0)
            val okHttp = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    attempts.incrementAndGet()
                    jsonResponse(chain, 404, """{"error":"not found"}""")
                }
                .build()
            val client = PcApiClient(prefs = prefs, okHttpClient = okHttp, getRetryBackoffMs = 0L)

            val res = withTimeout(5_000L) { client.getJson<Map<String, Boolean>>("/pc/api/missing") }
            assertTrue(res is ApiResult.Error)
            assertEquals(404, (res as ApiResult.Error).statusCode)
            assertEquals(1, attempts.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun postJson_doesNotAutoRetryOnTransientErrors() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val prefs = AppPrefs(
                dataStore = FakePreferencesDataStore(
                    initial = preferencesOf(stringPreferencesKey("server_url") to "https://host.ts.net"),
                ),
                scope = scope,
            )

            val ioAttempts = AtomicInteger(0)
            val ioClient = PcApiClient(
                prefs = prefs,
                okHttpClient = OkHttpClient.Builder()
                    .addInterceptor {
                        ioAttempts.incrementAndGet()
                        throw IOException("connection reset")
                    }
                    .build(),
                getRetryBackoffMs = 0L,
            )
            val ioRes = withTimeout(5_000L) { ioClient.postJson<Unit>("/pc/api/vpn", """{"enabled":true}""") }
            assertTrue(ioRes is ApiResult.Error)
            assertEquals(0, (ioRes as ApiResult.Error).statusCode)
            assertEquals(1, ioAttempts.get())

            val gatewayAttempts = AtomicInteger(0)
            val gatewayClient = PcApiClient(
                prefs = prefs,
                okHttpClient = OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        gatewayAttempts.incrementAndGet()
                        jsonResponse(chain, 503, """{"error":"busy"}""")
                    }
                    .build(),
                getRetryBackoffMs = 0L,
            )
            val gwRes = withTimeout(5_000L) { gatewayClient.postJson<Unit>("/pc/api/vpn", """{"enabled":true}""") }
            assertTrue(gwRes is ApiResult.Error)
            assertEquals(503, (gwRes as ApiResult.Error).statusCode)
            assertEquals(1, gatewayAttempts.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cloudflareFirst_attachesScopedHeadersAndNeverLeaksToExternalOrTailscale() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val prefs = AppPrefs(
                dataStore = FakePreferencesDataStore(
                    initial = preferencesOf(
                        stringPreferencesKey("server_url") to "https://host.ts.net",
                        stringPreferencesKey("api_url") to "https://api.neekhar.dev",
                        stringPreferencesKey("api_token") to "my-api-tok",
                        stringPreferencesKey("cf_access_client_id") to "cf-id",
                        stringPreferencesKey("cf_access_client_secret") to "cf-sec",
                    ),
                ),
                scope = scope,
            )
            val seen = mutableListOf<Triple<String, String?, String?>>()
            val okHttp = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val r = chain.request()
                    seen += Triple(r.url.toString(), r.header("Authorization"), r.header("CF-Access-Client-Id"))
                    jsonResponse(chain, 200, """{"ok":true}""")
                }
                .build()
            val transport = ApiTransportManager(
                prefs = prefs,
                probeClient = okHttp,
                scope = scope,
                vpnDetector = { false },
            )
            val client = PcApiClient(
                prefs = prefs,
                okHttpClient = okHttp,
                getRetryBackoffMs = 0L,
                transportManager = transport,
            )

            // 1. Relative /pc/api/* goes to Cloudflare with both tokens
            val apiRes = withTimeout(5_000L) { client.getJson<Map<String, Boolean>>("/pc/api/info") }
            assertTrue(apiRes is ApiResult.Success)
            assertEquals(ApiTransport.CLOUDFLARE, client.activeTransport.value)
            assertEquals(Triple("https://api.neekhar.dev/pc/api/info", "Bearer my-api-tok", "cf-id"), seen.last())

            // 2. forceTailscale goes to serverUrl with ZERO Cloudflare auth headers
            val tsRes = withTimeout(5_000L) {
                client.getJson<Map<String, Boolean>>("/pc/api/public-config", forceTailscale = true)
            }
            assertTrue(tsRes is ApiResult.Success)
            assertEquals(Triple("https://host.ts.net/pc/api/public-config", null, null), seen.last())

            // 3. External URL (e.g. GitHub) receives ZERO Cloudflare auth headers
            val extRes = withTimeout(5_000L) {
                client.getJson<Map<String, Boolean>>("https://github.com/ayushneekhar/pc-control/releases/latest/download/version.json")
            }
            assertTrue(extRes is ApiResult.Success)
            assertEquals(
                Triple("https://github.com/ayushneekhar/pc-control/releases/latest/download/version.json", null, null),
                seen.last(),
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun watchTailscaleOnlyPaths_detectedAccurately() {
        assertTrue(PcApiClient.isWatchTailscaleOnlyPath("/pc/api/watch/playback-info"))
        assertTrue(PcApiClient.isWatchTailscaleOnlyPath("/pc/api/watch/download-info?tmdbId=42"))
        assertTrue(PcApiClient.isWatchTailscaleOnlyPath("/pc/api/watch/transcode"))
        assertTrue(PcApiClient.isWatchTailscaleOnlyPath("/pc/api/watch/transcode/job123/file"))
        assertTrue(PcApiClient.isWatchTailscaleOnlyPath("/pc/api/watch/stream/abc/master.m3u8"))
        assertTrue(PcApiClient.isWatchTailscaleOnlyPath("/pc/api/watch/download/abc"))
        assertTrue(PcApiClient.isWatchTailscaleOnlyPath("/pc/api/watch/subtitles/abc/ms/1.vtt"))
        assertFalse(PcApiClient.isWatchTailscaleOnlyPath("/pc/api/watch/subtitles/search"))
        assertFalse(PcApiClient.isWatchTailscaleOnlyPath("/pc/api/watch/subtitles/download"))
        assertFalse(PcApiClient.isWatchTailscaleOnlyPath("/pc/api/watch/subtitles/offset"))
        assertFalse(PcApiClient.isWatchTailscaleOnlyPath("/pc/api/watch/home"))
        assertFalse(PcApiClient.isWatchTailscaleOnlyPath("/pc/api/watch/progress"))
        assertFalse(PcApiClient.isWatchTailscaleOnlyPath("/pc/api/jellyfin/tv/devices"))
    }

    @Test
    fun tailscaleTransportStability_requiresTwoFailuresWhileVpnActiveAndAutoReprobes() = runBlocking {
        assertEquals(1_500L, ApiTransportManager.TAILSCALE_PROBE_TIMEOUT_MS)
        assertEquals(10_000L, ApiTransportManager.TAILSCALE_AUTO_REPROBE_DELAY_MS)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val prefs = AppPrefs(
                dataStore = FakePreferencesDataStore(
                    initial = preferencesOf(
                        stringPreferencesKey("server_url") to "https://host.ts.net",
                        stringPreferencesKey("api_url") to "https://api.neekhar.dev",
                        stringPreferencesKey("api_token") to "my-api-tok",
                    ),
                ),
                scope = scope,
            )
            prefs.awaitLoaded()

            var vpnUp = true
            var probeSucceeds = true
            val probeCalls = java.util.concurrent.atomic.AtomicInteger(0)
            val okHttp = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    probeCalls.incrementAndGet()
                    if (probeSucceeds) {
                        jsonResponse(chain, 200, """{"ok":true}""")
                    } else {
                        throw IOException("cold handshake timeout")
                    }
                }
                .build()

            val transport = ApiTransportManager(
                prefs = prefs,
                probeClient = okHttp,
                scope = scope,
                vpnDetector = { vpnUp },
                autoReprobeDelayMs = 40L,
            )
            // Wait for initial init/onConfigChanged probe to complete so it cannot reset
            // consecutiveTailscaleFailures in the middle of the failure-threshold check below.
            withTimeout(2_000L) {
                while (probeCalls.get() < 1) {
                    kotlinx.coroutines.delay(10L)
                }
            }
            kotlinx.coroutines.delay(30L)
            transport.markTailscaleReachable()
            assertEquals(ApiTransport.TAILSCALE, transport.activeTransport.value)

            // Single transient failure while VPN is active does NOT demote
            transport.reportTailscaleFailure()
            assertEquals(ApiTransport.TAILSCALE, transport.activeTransport.value)

            // Second consecutive failure while VPN is active DOES demote to Cloudflare
            probeSucceeds = true
            transport.reportTailscaleFailure()
            assertEquals(ApiTransport.CLOUDFLARE, transport.activeTransport.value)

            // Scheduled auto-reprobe promotes back to Tailscale while VPN stays active
            withTimeout(2_000L) {
                while (transport.activeTransport.value != ApiTransport.TAILSCALE) {
                    kotlinx.coroutines.delay(15L)
                }
            }
            assertEquals(ApiTransport.TAILSCALE, transport.activeTransport.value)

            // VPN drop demotes immediately on the very first failure
            vpnUp = false
            transport.reportTailscaleFailure()
            assertEquals(ApiTransport.CLOUDFLARE, transport.activeTransport.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun postJson_withRetryOnTransportError_retriesOnceOnIoExceptionAndNotOnHttpError() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val prefs = AppPrefs(
                dataStore = FakePreferencesDataStore(
                    initial = preferencesOf(stringPreferencesKey("server_url") to "https://host.ts.net"),
                ),
                scope = scope,
            )

            val attempts = AtomicInteger(0)
            val seenTimeouts = mutableListOf<Int>()
            val okHttp = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    seenTimeouts += chain.readTimeoutMillis()
                    if (attempts.incrementAndGet() == 1) {
                        throw IOException("http2: received GOAWAY")
                    }
                    jsonResponse(chain, 200, """{"ok":true}""")
                }
                .build()
            val client = PcApiClient(prefs = prefs, okHttpClient = okHttp, getRetryBackoffMs = 0L)
            client.evictIdleConnections()

            val res = withTimeout(5_000L) {
                client.postJson<Map<String, Boolean>>(
                    pathOrUrl = "/pc/api/jellyfin/tv/command",
                    bodyJson = """{"command":"Pause"}""",
                    timeoutMs = 10_000L,
                    firstTailscaleTimeoutMs = 2_500L,
                    retryOnTransportError = true,
                )
            }
            assertTrue(res is ApiResult.Success)
            assertEquals(true, (res as ApiResult.Success).data["ok"])
            assertEquals(2, attempts.get())
            // First Tailscale attempt uses tight timeout; retry uses full timeout
            assertEquals(listOf(2_500, 10_000), seenTimeouts)

            // Client HTTP 404 is never retried even when retryOnTransportError = true
            val httpErrAttempts = AtomicInteger(0)
            val errClient = PcApiClient(
                prefs = prefs,
                okHttpClient = OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        httpErrAttempts.incrementAndGet()
                        jsonResponse(chain, 404, """{"error":"no active session"}""")
                    }
                    .build(),
                getRetryBackoffMs = 0L,
            )
            val errRes = withTimeout(5_000L) {
                errClient.postJson<Unit>(
                    pathOrUrl = "/pc/api/jellyfin/tv/command",
                    bodyJson = """{"command":"Pause"}""",
                    retryOnTransportError = true,
                )
            }
            assertTrue(errRes is ApiResult.Error)
            assertEquals(404, (errRes as ApiResult.Error).statusCode)
            assertEquals(1, httpErrAttempts.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun postJson_tailscaleTransportFailure_fallsBackToCloudflareWithFastFirstTimeout() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val prefs = AppPrefs(
                dataStore = FakePreferencesDataStore(
                    initial = preferencesOf(
                        stringPreferencesKey("server_url") to "https://host.ts.net",
                        stringPreferencesKey("api_url") to "https://api.neekhar.dev",
                        stringPreferencesKey("api_token") to "my-api-tok",
                        stringPreferencesKey("cf_access_client_id") to "cf-id",
                        stringPreferencesKey("cf_access_client_secret") to "cf-sec",
                    ),
                ),
                scope = scope,
            )
            prefs.awaitLoaded()

            val probeDone = CompletableDeferred<Unit>()
            val seenCalls = mutableListOf<Triple<String, Int, String?>>()
            val okHttp = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val url = req.url.toString()
                    if (url.endsWith("/pc/api/info")) {
                        probeDone.complete(Unit)
                        return@addInterceptor jsonResponse(chain, 200, """{"ok":true}""")
                    }
                    seenCalls += Triple(url, chain.readTimeoutMillis(), req.header("Authorization"))
                    if (url.startsWith("https://host.ts.net")) {
                        throw IOException("http2: received GOAWAY")
                    }
                    jsonResponse(chain, 200, """{"ok":true}""")
                }
                .build()
            val transport = ApiTransportManager(
                prefs = prefs,
                probeClient = okHttp,
                scope = scope,
                vpnDetector = { true },
            )
            withTimeout(2_000L) { probeDone.await() }
            delay(30L)
            transport.markTailscaleReachable()
            assertEquals(ApiTransport.TAILSCALE, transport.activeTransport.value)

            val client = PcApiClient(
                prefs = prefs,
                okHttpClient = okHttp,
                getRetryBackoffMs = 0L,
                transportManager = transport,
            )

            val res = withTimeout(5_000L) {
                client.postJson<Map<String, Boolean>>(
                    pathOrUrl = "/pc/api/jellyfin/tv/command",
                    bodyJson = """{"command":"Pause"}""",
                    timeoutMs = 6_000L,
                    firstTailscaleTimeoutMs = 2_500L,
                    retryOnTransportError = true,
                )
            }
            assertTrue(res is ApiResult.Success)
            assertEquals(2, seenCalls.size)
            // First attempt hit Tailscale with tight 2500ms timeout and no Cloudflare auth
            assertEquals(
                Triple("https://host.ts.net/pc/api/jellyfin/tv/command", 2_500, null),
                seenCalls[0],
            )
            // Immediate failover hit Cloudflare with full 6000ms timeout and scoped auth
            assertEquals(
                Triple("https://api.neekhar.dev/pc/api/jellyfin/tv/command", 6_000, "Bearer my-api-tok"),
                seenCalls[1],
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun mediaStreamingClientDisablesHttpCacheAndResolvesCloudflareFallback() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val tmpCacheDir = File(System.getProperty("java.io.tmpdir"), "pcc-test-http-cache-${System.nanoTime()}")
        try {
            val prefs = AppPrefs(
                dataStore = FakePreferencesDataStore(
                    initial = preferencesOf(
                        stringPreferencesKey("server_url") to "https://host.ts.net",
                        stringPreferencesKey("api_url") to "https://api.neekhar.dev",
                        stringPreferencesKey("api_token") to "my-api-tok",
                        stringPreferencesKey("cf_access_client_id") to "cf-id",
                        stringPreferencesKey("cf_access_client_secret") to "cf-secret",
                    ),
                ),
                scope = scope,
            )
            prefs.awaitLoaded()

            val cachedClient = OkHttpClient.Builder()
                .cache(Cache(tmpCacheDir, 1024L * 1024L))
                .build()
            val api = PcApiClient(prefs = prefs, okHttpClient = cachedClient)

            // Base client has cache, but mediaStreamingClient MUST disable it so 206 Range streams never hit stale 200 cache entries.
            assertNotNull(api.okHttpClient.cache)
            assertNull(api.mediaStreamingClient().cache)

            val relFallback = api.resolveCloudflareAttachment("/pc/api/chat/file/0123456789abcdef")
            assertNotNull(relFallback)
            assertEquals("https://api.neekhar.dev/pc/api/chat/file/0123456789abcdef", relFallback!!.first)
            assertEquals(
                mapOf(
                    "Authorization" to "Bearer my-api-tok",
                    "CF-Access-Client-Id" to "cf-id",
                    "CF-Access-Client-Secret" to "cf-secret",
                ),
                relFallback.second,
            )

            val tsFallback = api.resolveCloudflareAttachment("https://host.ts.net/pc/api/chat/file/0123456789abcdef?download=1")
            assertNotNull(tsFallback)
            assertEquals("https://api.neekhar.dev/pc/api/chat/file/0123456789abcdef?download=1", tsFallback!!.first)

            // Third-party external URLs never get rewritten or receive Cloudflare credentials.
            assertNull(api.resolveCloudflareAttachment("https://cdn.example.com/video.mp4"))
        } finally {
            scope.cancel()
            tmpCacheDir.deleteRecursively()
        }
    }

    @Test
    fun tailscaleLinkSignature_distinguishesTailscaleFromNonTailscaleVpns() {
        // Tailscale MagicDNS
        assertTrue(
            ApiTransportManager.hasTailscaleLinkSignature(
                dnsHosts = listOf("100.100.100.100"),
                linkAddresses = emptyList(),
            ),
        )
        // Tailscale CGNAT IPv4 (100.64.0.0/10) even without MagicDNS
        assertTrue(
            ApiTransportManager.hasTailscaleLinkSignature(
                dnsHosts = listOf("1.1.1.1"),
                linkAddresses = listOf(InetAddress.getByName("100.101.20.5")),
            ),
        )
        assertTrue(ApiTransportManager.isTailscaleAddress(InetAddress.getByName("100.64.0.1")))
        assertTrue(ApiTransportManager.isTailscaleAddress(InetAddress.getByName("100.127.255.254")))
        // Tailscale IPv6 ULA (fd7a:115c:a1e0::/48)
        assertTrue(ApiTransportManager.isTailscaleAddress(InetAddress.getByName("fd7a:115c:a1e0::1234")))
        // Tailscale search domain
        assertTrue(
            ApiTransportManager.hasTailscaleLinkSignature(
                dnsHosts = emptyList(),
                linkAddresses = emptyList(),
                domains = "tail65e4a4.ts.net",
            ),
        )

        // Non-Tailscale VPNs (AdGuard, Cloudflare WARP, ProtonVPN, boundaries outside 100.64.0.0/10)
        assertFalse(
            ApiTransportManager.hasTailscaleLinkSignature(
                dnsHosts = listOf("94.140.14.14"),
                linkAddresses = listOf(InetAddress.getByName("172.18.0.1")),
                domains = "adguard.local",
            ),
        )
        assertFalse(
            ApiTransportManager.hasTailscaleLinkSignature(
                dnsHosts = listOf("1.1.1.1"),
                linkAddresses = listOf(InetAddress.getByName("172.16.0.2")),
            ),
        )
        assertFalse(
            ApiTransportManager.hasTailscaleLinkSignature(
                dnsHosts = listOf("10.2.0.1"),
                linkAddresses = listOf(InetAddress.getByName("10.2.0.2")),
            ),
        )
        assertFalse(ApiTransportManager.isTailscaleAddress(InetAddress.getByName("100.63.255.255")))
        assertFalse(ApiTransportManager.isTailscaleAddress(InetAddress.getByName("100.128.0.1")))
    }

    @Test
    fun initialTransport_prefersCloudflareForMemberSessionsEvenWhenVpnActive() {
        val memberSnap = com.neekhar.pccontrol.core.storage.AppPrefsSnapshot(
            serverUrl = "https://host.ts.net",
            apiUrl = "https://api.neekhar.dev",
            userToken = "pcc_u_amrita",
            userRole = "member",
        )
        assertEquals(
            ApiTransport.CLOUDFLARE,
            ApiTransportManager.initialTransport(memberSnap, vpnActive = true),
        )

        val adminSnap = com.neekhar.pccontrol.core.storage.AppPrefsSnapshot(
            serverUrl = "https://host.ts.net",
            apiUrl = "https://api.neekhar.dev",
            apiToken = "admin-token",
        )
        assertEquals(
            ApiTransport.TAILSCALE,
            ApiTransportManager.initialTransport(adminSnap, vpnActive = true),
        )
        assertEquals(
            ApiTransport.CLOUDFLARE,
            ApiTransportManager.initialTransport(adminSnap, vpnActive = false),
        )
    }
}
