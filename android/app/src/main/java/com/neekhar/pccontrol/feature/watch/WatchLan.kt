package com.neekhar.pccontrol.feature.watch

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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

internal class ProbeCache {
    private var key = ""
    private var expires = 0L
    private var reachable = false

    @Synchronized
    fun check(networkKey: String, now: Long, probe: () -> Boolean): Boolean {
        if (networkKey != key || now >= expires) {
            reachable = probe()
            key = networkKey
            expires = now + 60_000
        }
        return reachable
    }
}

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
private val probes = ProbeCache()

internal class WatchLan(
    private val baseUrl: String,
    private val directUrl: String,
    private val serverId: String,
    private val token: String,
) {
    @Volatile private var failed = false

    // Called on the download worker or Media3 loader, never on the UI thread.
    fun select(context: Context): LanRoute? = runCatching {
        if (failed || token.isBlank() || serverId.isBlank()) return null
        val base = baseUrl.toHttpUrlOrNull() ?: return null
        val direct = directUrl.toHttpUrlOrNull() ?: return null
        if (base.scheme != "http" || !directUrl.startsWith("$baseUrl/Videos/") ||
            direct.host != base.host || direct.port != base.port || !base.host.matches(Regex("[0-9.]+"))) return null
        val ip = InetAddress.getByName(base.host)
        if (!ip.isSiteLocalAddress || ip.address.size != 4) return null
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        @Suppress("DEPRECATION")
        val wifi = cm.allNetworks.firstOrNull { network ->
            val caps = cm.getNetworkCapabilities(network) ?: return@firstOrNull false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                cm.getLinkProperties(network)?.routes?.any { !it.hasGateway() && it.matches(ip) } == true
        } ?: return null
        val client = OkHttpClient.Builder()
            .socketFactory(wifi.socketFactory).proxy(Proxy.NO_PROXY)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    if (hostname == HOST) listOf(ip) else throw UnknownHostException(hostname)
            })
            .followRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(600, TimeUnit.MILLISECONDS).readTimeout(5, TimeUnit.SECONDS)
            .eventListener(object : EventListener() {
                override fun callFailed(call: Call, ioe: IOException) {
                    if (!call.isCanceled()) failed = true
                }
            }).build()
        val key = "${wifi.networkHandle}/$baseUrl/$serverId"
        val reachable = probes.check(key, System.nanoTime() / 1_000_000) {
            val probe = client.newBuilder().eventListener(EventListener.NONE)
                .callTimeout(600, TimeUnit.MILLISECONDS)
                .readTimeout(600, TimeUnit.MILLISECONDS).build()
            fun get(path: String): String {
                val url = base.newBuilder().host(HOST).addPathSegments(path).build()
                return probe.newCall(Request.Builder().url(url).build()).execute().use {
                    if (!it.isSuccessful) throw IOException("LAN probe failed")
                    it.peekBody(8192).string()
                }
            }
            runCatching {
                matchesServer(get("System/Ping"), serverId) {
                    JSONObject(get("System/Info/Public")).getString("Id")
                }
            }.getOrDefault(false)
        }
        if (!reachable) return null
        LanRoute(client, direct.newBuilder().host(HOST).build(), token)
    }.getOrNull()

    fun stream(context: Context, proxy: OkHttpClient, original: Request): Call {
        val route = select(context) ?: return proxy.newCall(original)
        val client = route.client.newBuilder().addInterceptor { chain ->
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
                failed = true
                proxy.newCall(original).execute()
            }
        }.build()
        return client.newCall(route.request(original))
    }
}
