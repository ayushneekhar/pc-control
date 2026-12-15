package com.neekhar.pccontrol.feature.watch

import com.neekhar.pccontrol.feature.watch.downloads.WatchDownloadTransfer
import com.neekhar.pccontrol.feature.watch.downloads.WatchDownloadTransferResult
import com.neekhar.pccontrol.feature.watch.downloads.WatchOfflineHelpers
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.BufferedSource
import okio.buffer
import okio.source
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class WatchDownloadTransferTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun streamingBody(
        contentLength: Long,
        stream: InputStream,
        mediaType: MediaType = "video/mp4".toMediaType(),
    ): ResponseBody = object : ResponseBody() {
        override fun contentType(): MediaType = mediaType
        override fun contentLength(): Long = contentLength
        override fun source(): BufferedSource = stream.source().buffer()
    }

    private fun failingAfterBytesStream(
        data: ByteArray,
        failAfterBytes: Int,
        message: String = "stream was reset: CANCEL",
    ): InputStream = object : InputStream() {
        private var pos = 0

        override fun read(): Int {
            if (pos >= failAfterBytes) throw IOException(message)
            if (pos >= data.size) return -1
            return data[pos++].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos >= failAfterBytes) throw IOException(message)
            val remainingBeforeFail = failAfterBytes - pos
            val remainingInData = data.size - pos
            if (remainingInData <= 0) return -1
            val toRead = minOf(len, remainingBeforeFail, remainingInData)
            System.arraycopy(data, pos, b, off, toRead)
            pos += toRead
            return toRead
        }
    }

    private fun clientWithInterceptor(interceptor: Interceptor): OkHttpClient =
        OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .addInterceptor(interceptor)
            .build()

    @Test
    fun `LAN selection requires both a Jellyfin ping and matching server identity`() {
        assertTrue(matchesServer("\"Jellyfin Server\"", "home") { "home" })
        assertEquals(false, matchesServer("Jellyfin Server", "home") { "other" })
        assertEquals(false, matchesServer("captive portal", "home") { error("unexpected request") })
    }

    @Test
    fun `probe caches success for 60s but failure for only 5s`() {
        val cache = ProbeCache()
        assertTrue(cache.check("home", 0) { true })
        assertTrue(cache.check("home", 59_999) { error("cached") })
        assertEquals(false, cache.check("home", 60_000) { false })
        assertEquals(false, cache.check("home", 64_999) { error("cached") })
        assertTrue(cache.check("home", 65_000) { true })
        assertTrue(cache.check("new wifi", 65_001) { true })
        assertEquals(PROBE_FAIL_TTL_MS, 5_000L)
        assertEquals(PROBE_OK_TTL_MS, 60_000L)
    }

    @Test
    fun `probe falls back to default socket when wifi-bound socket fails`() {
        val cache = ProbeCache()
        val failures = mutableListOf<String>()
        val candidates = listOf(LanCandidate("wifi:1/x", "wifi"), LanCandidate("default:1/x", "default"))
        val chosen = firstReachable(candidates, cache, 0, onFailure = { key, _ -> failures += key }) {
            if (it == "wifi") throw IOException("EPERM bind") else true
        }
        assertEquals("default", chosen?.socketFactory)
        assertEquals(listOf("wifi:1/x"), failures)
        // Wifi failure is negatively cached briefly; default success stays cached.
        val again = firstReachable(candidates, cache, 4_999) { error("cached") }
        assertEquals("default", again?.socketFactory)
        // After 5s the wifi socket is retried and preferred again if it works.
        val retried = firstReachable(candidates, cache, 5_000) { it == "wifi" }
        assertEquals("wifi", retried?.socketFactory)
    }

    @Test
    fun `probe uses default socket when no wifi network is found and reports total failure`() {
        val cache = ProbeCache()
        val only = listOf(LanCandidate("default:0/x", "default"))
        assertEquals("default", firstReachable(only, cache, 0) { true }?.socketFactory)
        val failures = mutableListOf<Throwable?>()
        val none = firstReachable(listOf(LanCandidate("default:9/x", "default")), cache, 0,
            onFailure = { _, e -> failures += e }) { false }
        assertEquals(null, none)
        assertEquals(listOf<Throwable?>(null), failures)
    }

    @Test
    fun `blank expected media source accepts download-info`() {
        assertTrue(mediaSourceMatches("", "abc"))
        assertTrue(mediaSourceMatches(null, "abc"))
        assertTrue(mediaSourceMatches("abc", "abc"))
        assertEquals(false, mediaSourceMatches("abc", "def"))
    }

    @Test
    fun `LAN disconnect resumes over Tailscale at flushed offset without leaking token`() {
        val data = ByteArray(10_000) { it.toByte() }
        val file = File(tempFolder.root, "lan.mkv")
        file.writeBytes(data.copyOf(100))
        val lan = clientWithInterceptor { chain ->
            val req = chain.request()
            assertEquals("MediaBrowser Token=\"user-token\"", req.header("Authorization"))
            assertEquals("bytes=100-", req.header("Range"))
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(206).message("Partial")
                .header("Content-Range", "bytes 100-9999/10000")
                .body(streamingBody(9900L, failingAfterBytesStream(data.copyOfRange(100, 10000), 4000)))
                .build()
        }
        val proxy = clientWithInterceptor { chain ->
            val req = chain.request()
            assertEquals("hp.tail1234.ts.net", req.url.host)
            assertEquals(null, req.header("Authorization"))
            assertEquals("bytes=4100-", req.header("Range"))
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(206).message("Partial")
                .header("Content-Range", "bytes 4100-9999/10000")
                .body(data.copyOfRange(4100, 10000).toResponseBody()).build()
        }
        val transports = mutableListOf<String?>()
        val result = WatchDownloadTransfer.downloadWithResume(
            proxy, "https://hp.tail1234.ts.net/video", "test", file, 10000L, { false }, { false },
            lan = LanRoute(lan, "http://jellyfin.watch.invalid/video".toHttpUrl(), "user-token"),
            onTransportChanged = { transports.add(it) },
            sleepStepMs = { error("unexpected backoff") },
        )
        assertTrue(result is WatchDownloadTransferResult.Completed)
        assertEquals(listOf("LAN", "Tailscale"), transports)
        assertArrayEquals(data, file.readBytes())
    }

    private val lanUrl = "http://jellyfin.watch.invalid/video".toHttpUrl()
    private val proxyUrl = "https://hp.tail1234.ts.net/video"

    /** Serves [data] from the requested Range offset, dropping the connection after [failAfter] bytes if set. */
    private fun rangeClient(data: ByteArray, seenRanges: MutableList<String?>, failAfter: Int? = null) =
        clientWithInterceptor { chain ->
            val req = chain.request()
            val range = req.header("Range")
            seenRanges += range
            val start = range?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
            val tail = data.copyOfRange(start, data.size)
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                .code(if (range == null) 200 else 206).message("OK")
                .header("Content-Range", "bytes $start-${data.size - 1}/${data.size}")
                .body(
                    if (failAfter == null) tail.toResponseBody()
                    else streamingBody(tail.size.toLong(), failingAfterBytesStream(tail, failAfter)),
                )
                .build()
        }

    @Test
    fun `transient LAN failures re-resolve and resume over LAN with progress resetting the retry budget`() {
        val data = ByteArray(10_000) { it.toByte() }
        val file = File(tempFolder.root, "lan_roam.mkv")
        val ranges = mutableListOf<String?>()
        val transports = mutableListOf<String?>()
        val sleeps = mutableListOf<Long>()
        var resolves = 0
        val flaky = LanRoute(rangeClient(data, ranges, failAfter = 2_000), lanUrl, "user-token")
        val healthy = LanRoute(rangeClient(data, ranges), lanUrl, "user-token")

        val result = WatchDownloadTransfer.downloadWithResume(
            clientWithInterceptor { error("must stay on LAN") },
            proxyUrl, "test", file, 10_000L, { false }, { false },
            lan = flaky,
            lanResolver = { if (++resolves < 4) flaky else healthy },
            onTransportChanged = { transports += it },
            sleepStepMs = { sleeps += it },
        )

        assertEquals(WatchDownloadTransferResult.Completed(10_000L), result)
        assertEquals(listOf(null, "bytes=2000-", "bytes=4000-", "bytes=6000-", "bytes=8000-"), ranges)
        assertEquals(4, resolves) // More than MAX_LAN_RETRIES, since every attempt made progress.
        assertEquals(4_000L, sleeps.sum())
        assertEquals(listOf<String?>("LAN"), transports)
        assertArrayEquals(data, file.readBytes())
    }

    @Test
    fun `LAN returning on the second probe still resumes over LAN`() {
        val data = ByteArray(5_000) { it.toByte() }
        val file = File(tempFolder.root, "lan_slow_roam.mkv")
        val ranges = mutableListOf<String?>()
        val transports = mutableListOf<String?>()
        val sleeps = mutableListOf<Long>()
        var resolves = 0

        val result = WatchDownloadTransfer.downloadWithResume(
            clientWithInterceptor { error("must stay on LAN") },
            proxyUrl, "test", file, 5_000L, { false }, { false },
            lan = LanRoute(rangeClient(data, ranges, failAfter = 1_000), lanUrl, "user-token"),
            lanResolver = {
                if (++resolves == 1) null else LanRoute(rangeClient(data, ranges), lanUrl, "user-token")
            },
            onTransportChanged = { transports += it },
            sleepStepMs = { sleeps += it },
        )

        assertEquals(WatchDownloadTransferResult.Completed(5_000L), result)
        assertEquals(listOf(null, "bytes=1000-"), ranges)
        assertEquals(3_000L, sleeps.sum())
        assertEquals(listOf<String?>("LAN"), transports)
        assertArrayEquals(data, file.readBytes())
    }

    @Test
    fun `unreachable LAN re-probe falls back to Tailscale with Range resume`() {
        val data = ByteArray(10_000) { it.toByte() }
        val file = File(tempFolder.root, "lan_gone.mkv")
        val lanRanges = mutableListOf<String?>()
        val proxyRanges = mutableListOf<String?>()
        val transports = mutableListOf<String?>()
        var resolves = 0

        val result = WatchDownloadTransfer.downloadWithResume(
            rangeClient(data, proxyRanges),
            proxyUrl, "test", file, 10_000L, { false }, { false },
            lan = LanRoute(rangeClient(data, lanRanges, failAfter = 4_000), lanUrl, "user-token"),
            lanResolver = { resolves++; null },
            onTransportChanged = { transports += it },
            sleepStepMs = {},
        )

        assertEquals(WatchDownloadTransferResult.Completed(10_000L), result)
        assertEquals(WatchDownloadTransfer.MAX_LAN_RETRIES, resolves)
        assertEquals(listOf<String?>(null), lanRanges)
        assertEquals(listOf<String?>("bytes=4000-"), proxyRanges)
        assertEquals(listOf<String?>("LAN", "Tailscale"), transports)
        assertArrayEquals(data, file.readBytes())
    }

    @Test
    fun `LAN that probes fine but never transfers falls back after two retries`() {
        val data = ByteArray(3_000) { it.toByte() }
        val file = File(tempFolder.root, "lan_stuck.mkv")
        val proxyRanges = mutableListOf<String?>()
        val transports = mutableListOf<String?>()
        val sleeps = mutableListOf<Long>()
        var lanCalls = 0
        val dead = LanRoute(clientWithInterceptor { lanCalls++; throw IOException("reset") }, lanUrl, "user-token")

        val result = WatchDownloadTransfer.downloadWithResume(
            rangeClient(data, proxyRanges),
            proxyUrl, "test", file, 3_000L, { false }, { false },
            lan = dead,
            lanResolver = { dead },
            onTransportChanged = { transports += it },
            sleepStepMs = { sleeps += it },
        )

        assertEquals(WatchDownloadTransferResult.Completed(3_000L), result)
        assertEquals(1 + WatchDownloadTransfer.MAX_LAN_RETRIES, lanCalls)
        assertEquals(3_000L, sleeps.sum())
        assertEquals(listOf<String?>("LAN", "Tailscale"), transports)
        assertArrayEquals(data, file.readBytes())
    }

    @Test
    fun `pausing or cancelling during LAN retry backoff exits without re-probing`() {
        for (cancel in listOf(false, true)) {
            val file = File(tempFolder.root, "lan_stop_$cancel.mkv")
            var stopped = false
            val result = WatchDownloadTransfer.downloadWithResume(
                clientWithInterceptor { error("unexpected proxy call") },
                proxyUrl, "test", file, 3_000L,
                isCancelled = { cancel && stopped },
                isPaused = { !cancel && stopped },
                lan = LanRoute(clientWithInterceptor { throw IOException("reset") }, lanUrl, "user-token"),
                lanResolver = { error("unexpected re-probe") },
                sleepStepMs = { stopped = true },
            )
            val expected = if (cancel) WatchDownloadTransferResult.Cancelled
            else WatchDownloadTransferResult.Paused(0L, 3_000L)
            assertEquals(expected, result)
        }
    }

    @Test
    fun `playback falls back once then stays on the proxy without re-probing LAN`() {
        val watchLan = WatchLan("http://192.168.1.2:8096", "http://192.168.1.2:8096/Videos/1/stream", "id", "token")
        var lanCalls = 0
        var resolves = 0
        // Fail below the interceptors, as a real network failure would.
        val networkFailure = LanRoute(
            OkHttpClient.Builder().retryOnConnectionFailure(false).dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    lanCalls++
                    throw IOException("network down")
                }
            }).build(),
            lanUrl, "token",
        )
        val proxy = rangeClient(ByteArray(10), mutableListOf())
        val request = Request.Builder().url(proxyUrl).build()
        repeat(2) {
            watchLan.stream(proxy, request) { resolves++; networkFailure }.execute().use {
                assertEquals(200, it.code)
                assertEquals(10, it.body!!.bytes().size)
            }
        }
        assertEquals(1, resolves)
        assertEquals(1, lanCalls)
    }

    @Test
    fun `classifyDownloadTransport maps RFC-1918 LAN, Tailscale, and Cloudflare URLs`() {
        assertEquals("LAN", WatchOfflineHelpers.classifyDownloadTransport("http://192.168.1.50:8096/Videos/1/stream"))
        assertEquals("LAN", WatchOfflineHelpers.classifyDownloadTransport("http://10.0.0.12:8096/Videos/1/stream"))
        assertEquals("LAN", WatchOfflineHelpers.classifyDownloadTransport("http://172.16.0.5:8096/Videos/1/stream"))
        assertEquals("LAN", WatchOfflineHelpers.classifyDownloadTransport("http://172.31.255.1:8096/Videos/1/stream"))

        assertEquals("Tailscale", WatchOfflineHelpers.classifyDownloadTransport("https://hp-pavilion.tail1234.ts.net/pc/api/watch/download/1"))
        assertEquals("Tailscale", WatchOfflineHelpers.classifyDownloadTransport("https://hp.ts.net/pc/api/watch/download/1"))
        assertEquals("Tailscale", WatchOfflineHelpers.classifyDownloadTransport("http://100.64.0.1:1990/pc/api/watch/download/1"))
        assertEquals("Tailscale", WatchOfflineHelpers.classifyDownloadTransport("https://100.101.102.103/pc/api/watch/download/1"))

        assertEquals("Cloudflare", WatchOfflineHelpers.classifyDownloadTransport("https://api.neekhar.dev/pc/api/watch/download/1"))
        assertEquals("Cloudflare", WatchOfflineHelpers.classifyDownloadTransport("https://cdn.example.com/movie.mkv"))
        assertEquals("Cloudflare", WatchOfflineHelpers.classifyDownloadTransport("http://172.15.0.1:8096/Videos/1/stream"))
        assertEquals("Cloudflare", WatchOfflineHelpers.classifyDownloadTransport("http://172.32.0.1:8096/Videos/1/stream"))

        assertEquals(null, WatchOfflineHelpers.classifyDownloadTransport(null))
        assertEquals(null, WatchOfflineHelpers.classifyDownloadTransport(""))
        assertEquals(null, WatchOfflineHelpers.classifyDownloadTransport("/pc/api/watch/download/1"))
    }

    @Test
    fun `transient stream reset mid-transfer automatically resumes with Range and completes intact`() {
        val fullPayload = ByteArray(16_384) { (it % 251).toByte() }
        val videoFile = File(tempFolder.root, "movie.mp4")
        val seenRanges = mutableListOf<String?>()
        val attempts = AtomicInteger(0)
        val sleeps = mutableListOf<Long>()

        val client = clientWithInterceptor { chain ->
            val attempt = attempts.incrementAndGet()
            val req = chain.request()
            seenRanges.add(req.header("Range"))
            when (attempt) {
                1 -> Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(
                        streamingBody(
                            contentLength = fullPayload.size.toLong(),
                            stream = failingAfterBytesStream(fullPayload, failAfterBytes = 6_000),
                        ),
                    )
                    .build()
                2 -> {
                    val tail = fullPayload.copyOfRange(6_000, fullPayload.size)
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(206)
                        .message("Partial Content")
                        .header("Content-Range", "bytes 6000-${fullPayload.size - 1}/${fullPayload.size}")
                        .body(
                            streamingBody(
                                contentLength = tail.size.toLong(),
                                stream = failingAfterBytesStream(tail, failAfterBytes = 5_000),
                            ),
                        )
                        .build()
                }
                else -> {
                    val tail = fullPayload.copyOfRange(11_000, fullPayload.size)
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(206)
                        .message("Partial Content")
                        .header("Content-Range", "bytes 11000-${fullPayload.size - 1}/${fullPayload.size}")
                        .body(tail.toResponseBody("video/mp4".toMediaType()))
                        .build()
                }
            }
        }

        val result = WatchDownloadTransfer.downloadWithResume(
            client = client,
            url = "https://hp.ts.net/pc/api/watch/download/item1",
            userAgent = "PcControl-Test",
            videoFile = videoFile,
            initialTotalBytes = fullPayload.size.toLong(),
            isCancelled = { false },
            isPaused = { false },
            sleepStepMs = { sleeps.add(it) },
        )

        assertEquals(WatchDownloadTransferResult.Completed(fullPayload.size.toLong()), result)
        assertEquals(listOf(null, "bytes=6000-", "bytes=11000-"), seenRanges)
        assertArrayEquals(fullPayload, videoFile.readBytes())
        assertTrue(sleeps.sum() == 2_000L)
    }

    @Test
    fun `early EOF before Content-Length resumes remaining bytes instead of finalizing truncated file`() {
        val fullPayload = ByteArray(10_000) { ((it * 7) % 256).toByte() }
        val videoFile = File(tempFolder.root, "early_eof.mp4")
        val seenRanges = mutableListOf<String?>()
        val attempts = AtomicInteger(0)

        val client = clientWithInterceptor { chain ->
            val attempt = attempts.incrementAndGet()
            val req = chain.request()
            seenRanges.add(req.header("Range"))
            if (attempt == 1) {
                val truncated = fullPayload.copyOfRange(0, 4_096)
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(
                        streamingBody(
                            contentLength = fullPayload.size.toLong(),
                            stream = truncated.inputStream(),
                        ),
                    )
                    .build()
            } else {
                val remainder = fullPayload.copyOfRange(4_096, fullPayload.size)
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(206)
                    .message("Partial Content")
                    .header("Content-Range", "bytes 4096-${fullPayload.size - 1}/${fullPayload.size}")
                    .body(remainder.toResponseBody("video/mp4".toMediaType()))
                    .build()
            }
        }

        val result = WatchDownloadTransfer.downloadWithResume(
            client = client,
            url = "https://hp.ts.net/pc/api/watch/download/item2",
            userAgent = "PcControl-Test",
            videoFile = videoFile,
            initialTotalBytes = fullPayload.size.toLong(),
            isCancelled = { false },
            isPaused = { false },
            sleepStepMs = {},
        )

        assertEquals(WatchDownloadTransferResult.Completed(fullPayload.size.toLong()), result)
        assertEquals(listOf(null, "bytes=4096-"), seenRanges)
        assertArrayEquals(fullPayload, videoFile.readBytes())
    }

    @Test
    fun `unexpected 200 response on Range request truncates and rewrites cleanly from byte zero`() {
        val fullPayload = ByteArray(8_192) { ((it * 3) % 251).toByte() }
        val videoFile = File(tempFolder.root, "rewrite.mp4").apply {
            writeBytes(ByteArray(2_048) { 0x55 })
        }

        val client = clientWithInterceptor { chain ->
            val req = chain.request()
            assertEquals("bytes=2048-", req.header("Range"))
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(fullPayload.toResponseBody("video/mp4".toMediaType()))
                .build()
        }

        val result = WatchDownloadTransfer.downloadWithResume(
            client = client,
            url = "https://hp.ts.net/pc/api/watch/download/item3",
            userAgent = "PcControl-Test",
            videoFile = videoFile,
            initialTotalBytes = fullPayload.size.toLong(),
            isCancelled = { false },
            isPaused = { false },
            sleepStepMs = {},
        )

        assertEquals(WatchDownloadTransferResult.Completed(fullPayload.size.toLong()), result)
        assertArrayEquals(fullPayload, videoFile.readBytes())
    }

    @Test
    fun `progress resets consecutive failure counter across multiple drops`() {
        val fullPayload = ByteArray(6_000) { (it % 199).toByte() }
        val videoFile = File(tempFolder.root, "reset_counter.mp4")
        val attempts = AtomicInteger(0)

        val client = clientWithInterceptor { chain ->
            val req = chain.request()
            val n = attempts.incrementAndGet()
            when {
                n in 1..4 -> throw IOException("stream was reset: INTERNAL_ERROR")
                n == 5 -> Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(
                        streamingBody(
                            contentLength = fullPayload.size.toLong(),
                            stream = failingAfterBytesStream(fullPayload, failAfterBytes = 3_000),
                        ),
                    )
                    .build()
                n in 6..10 -> throw IOException("stream was reset: CANCEL")
                else -> {
                    val tail = fullPayload.copyOfRange(3_000, fullPayload.size)
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(206)
                        .message("Partial Content")
                        .header("Content-Range", "bytes 3000-${fullPayload.size - 1}/${fullPayload.size}")
                        .body(tail.toResponseBody("video/mp4".toMediaType()))
                        .build()
                }
            }
        }

        val result = WatchDownloadTransfer.downloadWithResume(
            client = client,
            url = "https://hp.ts.net/pc/api/watch/download/item4",
            userAgent = "PcControl-Test",
            videoFile = videoFile,
            initialTotalBytes = fullPayload.size.toLong(),
            isCancelled = { false },
            isPaused = { false },
            sleepStepMs = {},
        )

        assertEquals(WatchDownloadTransferResult.Completed(fullPayload.size.toLong()), result)
        assertEquals(11, attempts.get())
        assertArrayEquals(fullPayload, videoFile.readBytes())
    }

    @Test
    fun `fails after exhausting max consecutive zero-progress retries with expected backoff`() {
        val videoFile = File(tempFolder.root, "exhausted.mp4")
        val attempts = AtomicInteger(0)
        var totalSleptMs = 0L

        val client = clientWithInterceptor {
            attempts.incrementAndGet()
            throw IOException("stream was reset: CANCEL")
        }

        val result = WatchDownloadTransfer.downloadWithResume(
            client = client,
            url = "https://hp.ts.net/pc/api/watch/download/item5",
            userAgent = "PcControl-Test",
            videoFile = videoFile,
            initialTotalBytes = 5_000L,
            isCancelled = { false },
            isPaused = { false },
            sleepStepMs = { totalSleptMs += it },
        )

        assertTrue(result is WatchDownloadTransferResult.Failed)
        val failed = result as WatchDownloadTransferResult.Failed
        assertEquals("stream was reset: CANCEL", failed.errorMessage)
        assertEquals(WatchDownloadTransfer.MAX_TRANSIENT_RETRIES + 1, attempts.get())
        assertEquals(WatchDownloadTransfer.RETRY_BACKOFF_MS.sum(), totalSleptMs)
    }

    @Test
    fun `non-retryable 404 fails immediately without retrying`() {
        val videoFile = File(tempFolder.root, "missing.mp4")
        val attempts = AtomicInteger(0)

        val client = clientWithInterceptor { chain ->
            attempts.incrementAndGet()
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(404)
                .message("Not Found")
                .body("not found".toResponseBody("text/plain".toMediaType()))
                .build()
        }

        val result = WatchDownloadTransfer.downloadWithResume(
            client = client,
            url = "https://hp.ts.net/pc/api/watch/download/missing",
            userAgent = "PcControl-Test",
            videoFile = videoFile,
            initialTotalBytes = 5_000L,
            isCancelled = { false },
            isPaused = { false },
            sleepStepMs = {},
        )

        assertEquals(1, attempts.get())
        assertEquals(
            WatchDownloadTransferResult.Failed(
                downloadedBytes = 0L,
                totalBytes = 5_000L,
                errorMessage = "Download failed (HTTP 404)",
            ),
            result,
        )
    }

    @Test
    fun `pausing during retry backoff exits cleanly as Paused without another attempt`() {
        val videoFile = File(tempFolder.root, "paused_backoff.mp4")
        val paused = AtomicBoolean(false)
        val attempts = AtomicInteger(0)

        val client = clientWithInterceptor {
            attempts.incrementAndGet()
            throw IOException("stream was reset: CANCEL")
        }

        val result = WatchDownloadTransfer.downloadWithResume(
            client = client,
            url = "https://hp.ts.net/pc/api/watch/download/pause_me",
            userAgent = "PcControl-Test",
            videoFile = videoFile,
            initialTotalBytes = 5_000L,
            isCancelled = { false },
            isPaused = { paused.get() },
            sleepStepMs = { paused.set(true) },
        )

        assertEquals(1, attempts.get())
        assertEquals(
            WatchDownloadTransferResult.Paused(downloadedBytes = 0L, totalBytes = 5_000L),
            result,
        )
    }
}
