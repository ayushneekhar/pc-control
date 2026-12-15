package com.neekhar.pccontrol.feature.watch

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import okhttp3.Call
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

internal const val PROBE_OK_TTL_MS = 60_000L
internal const val PROBE_FAIL_TTL_MS = 5_000L

internal class ProbeCache {
    private val entries = HashMap<String, Pair<Boolean, Long>>()

    @Synchronized
    fun check(networkKey: String, now: Long, probe: () -> Boolean): Boolean {
        entries[networkKey]?.let { (reachable, expires) -> if (now < expires) return reachable }
        val reachable = probe()
        if (entries.size > 16) entries.clear()
        entries[networkKey] = reachable to now + if (reachable) PROBE_OK_TTL_MS else PROBE_FAIL_TTL_MS
        return reachable
    }
}

/** A way to open sockets to the LAN host: bound to the Wi-Fi network, or the process default. */
internal class LanCandidate<T>(val key: String, val socketFactory: T)

/**
 * Probes candidates in order and returns the first that reaches the expected server.
 * Tailscale on Android leaves RFC-1918 LAN traffic outside the tunnel, so the default
 * socket factory is a valid fallback when a Wi-Fi-bound socket fails.
 */
internal fun <T> firstReachable(
    candidates: List<LanCandidate<T>>,
    cache: ProbeCache,
    now: Long,
    onFailure: (key: String, error: Throwable?) -> Unit = { _, _ -> },
    probe: (T) -> Boolean,
): LanCandidate<T>? = candidates.firstOrNull { candidate ->
    cache.check(candidate.key, now) {
        val result = runCatching { probe(candidate.socketFactory) }
        val ok = result.getOrDefault(false)
        if (!ok) onFailure(candidate.key, result.exceptionOrNull())
        ok
    }
}

/** Blank expected id means the server picked the source; accept whatever download-info returned. */
internal fun mediaSourceMatches(expected: String?, actual: String?): Boolean =
    expected.isNullOrBlank() || expected == actual

internal class LanRoute(val client: OkHttpClient, val url: HttpUrl, private val token: String) {
    fun request(original: Request): Request = Request.Builder().url(url)
        .header("Authorization", "MediaBrowser Token=\"$token\"")
        .apply {
            for (name in listOf("Range", "User-Agent", "Accept-Encoding")) {
                original.header(name)?.let { header(name, it) }
            }
        }.build()
}

internal fun matchesServer(ping: String, expectedId: String, readId: () -> String): Boolean =
    ping.trim().trim('"') == "Jellyfin Server" && expectedId.isNotBlank() && readId() == expectedId

private const val HOST = "jellyfin.watch.invalid"
private const val TAG = "WatchLan"
private fun ByteArray.toU32(): Long = fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xFF) }
private val probes = ProbeCache()

internal class WatchLan(
    private val baseUrl: String,
    private val directUrl: String,
    private val serverId: String,
    private val token: String,
) {
    // Playback only: once a LAN stream fails, later Media3 opens stay on the proxy instead of looping.
    @Volatile private var streamFailed = false

    // Safe to call again after a failure: each call re-reads the current networks and re-probes via ProbeCache.
    // Called on the download worker or Media3 loader, never on the UI thread.
    fun select(context: Context): LanRoute? = runCatching {
        if (token.isBlank() || serverId.isBlank()) return null
        val base = baseUrl.toHttpUrlOrNull() ?: return null
        val direct = directUrl.toHttpUrlOrNull() ?: return null
        if (base.scheme != "http" || !directUrl.startsWith("$baseUrl/Videos/") ||
            direct.host != base.host || direct.port != base.port || !base.host.matches(Regex("[0-9.]+"))) return null
        val ip = InetAddress.getByName(base.host)
        if (!ip.isSiteLocalAddress || ip.address.size != 4) return null
        val cm = context.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val wifiNetworks = cm?.allNetworks.orEmpty().filter { network ->
            val caps = cm?.getNetworkCapabilities(network) ?: return@filter false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        }
        // Prefer the Wi-Fi network whose subnet contains the server; it's a hint, not a gate.
        val wifi = wifiNetworks.firstOrNull { network ->
            cm?.getLinkProperties(network)?.linkAddresses?.any { la ->
                val a = la.address.address
                val prefix = la.prefixLength
                a.size == 4 && prefix in 1..32 && run {
                    val mask = (-1L shl (32 - prefix)) and 0xFFFFFFFFL
                    (a.toU32() and mask) == (ip.address.toU32() and mask)
                }
            } == true
        } ?: wifiNetworks.firstOrNull()
        val candidates = buildList {
            if (wifi != null) add(LanCandidate("wifi:${wifi.networkHandle}/$baseUrl/$serverId", wifi.socketFactory))
            add(LanCandidate("default:${wifi?.networkHandle ?: 0}/$baseUrl/$serverId", SocketFactory.getDefault()))
        }
        fun clientFor(factory: SocketFactory) = OkHttpClient.Builder()
            .socketFactory(factory).proxy(Proxy.NO_PROXY)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    if (hostname == HOST) listOf(ip) else throw UnknownHostException(hostname)
            })
            .followRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(1500, TimeUnit.MILLISECONDS).readTimeout(30, TimeUnit.SECONDS)
            .build()
        val chosen = firstReachable(
            candidates, probes, System.nanoTime() / 1_000_000,
            onFailure = { key, error ->
                Log.w(TAG, "LAN probe failed via ${key.substringBefore('/')} to ${base.host}:${base.port}: " +
                    (error?.let { "${it.javaClass.simpleName}: ${it.message}" } ?: "server mismatch"))
            },
        ) { factory ->
            val probe = clientFor(factory).newBuilder()
                .callTimeout(2500, TimeUnit.MILLISECONDS)
                .readTimeout(2500, TimeUnit.MILLISECONDS).build()
            fun get(path: String): String {
                val url = base.newBuilder().host(HOST).addPathSegments(path).build()
                return probe.newCall(Request.Builder().url(url).build()).execute().use {
                    if (!it.isSuccessful) throw IOException("HTTP ${it.code} on $path")
                    it.peekBody(8192).string()
                }
            }
            matchesServer(get("System/Ping"), serverId) {
                JSONObject(get("System/Info/Public")).getString("Id")
            }
        } ?: return null
        val client = clientFor(chosen.socketFactory)
        LanRoute(client, direct.newBuilder().host(HOST).build(), token)
    }.onFailure { Log.w(TAG, "LAN route selection failed: ${it.javaClass.simpleName}: ${it.message}") }.getOrNull()

    fun stream(context: Context, proxy: OkHttpClient, original: Request): Call =
        stream(proxy, original) { select(context) }

    internal fun stream(proxy: OkHttpClient, original: Request, resolveRoute: () -> LanRoute?): Call {
        val route = (if (streamFailed) null else resolveRoute()) ?: return proxy.newCall(original)
        val client = route.client.newBuilder()
            .readTimeout(5, TimeUnit.SECONDS) // Playback must fall back before its buffer drains.
            .eventListener(object : EventListener() {
                override fun callFailed(call: Call, ioe: IOException) {
                    if (!call.isCanceled()) streamFailed = true
                }
            })
            .addInterceptor { chain ->
                val response = try {
                    chain.proceed(chain.request())
                } catch (e: IOException) {
                    if (chain.call().isCanceled()) throw e
                    null
                }
                if (response != null && response.code in listOf(200, 206)) {
                    response.newBuilder().request(original).build()
                } else {
                    response?.close()
                    streamFailed = true
                    proxy.newCall(original).execute()
                }
            }.build()
        return client.newCall(route.request(original))
    }
}
