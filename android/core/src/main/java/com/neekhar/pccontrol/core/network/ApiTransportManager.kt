package com.neekhar.pccontrol.core.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import com.neekhar.pccontrol.core.storage.AppPrefs
import com.neekhar.pccontrol.core.storage.AppPrefsSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Active API transport used for `/pc/api/...` requests.
 *
 * - [CLOUDFLARE]: Public API via `apiUrl` (`https://api.neekhar.dev`) with Cloudflare Access +
 *   API Bearer dual authentication. Always the immediate initial transport when configured.
 * - [TAILSCALE]: Direct Tailscale Serve origin (`serverUrl`), promoted opportunistically via a
 *   1,500 ms probe only when a Tailscale VPN is detected as active.
 */
enum class ApiTransport(val label: String) {
    CLOUDFLARE("Cloudflare"),
    TAILSCALE("Tailscale"),
}

/**
 * Event-driven, zero-polling transport manager switching between Cloudflare and Tailscale.
 *
 * Uses [ConnectivityManager.registerDefaultNetworkCallback] (requires only `ACCESS_NETWORK_STATE`,
 * no Location permission) to detect VPN presence and network transitions:
 * - If public API is configured (`apiUrl` and `apiToken` non-blank):
 *   - Starts on [ApiTransport.TAILSCALE] optimistically when VPN is active, otherwise [ApiTransport.CLOUDFLARE].
 *   - If Tailscale VPN is not active: stays on [ApiTransport.CLOUDFLARE] with zero probes.
 *   - If Tailscale VPN is active (at start or on network/VPN change): fires a one-shot
 *     1,500 ms `GET <serverUrl>/pc/api/info` probe; promotes to [ApiTransport.TAILSCALE] on HTTP 200.
 *   - If VPN drops: immediately flips back to [ApiTransport.CLOUDFLARE].
 *   - While VPN is still active: requires 2 consecutive transport failures (`statusCode == 0`) before
 *     demoting to [ApiTransport.CLOUDFLARE], and schedules a 10 s auto-reprobe back to Tailscale.
 * - If public API is not configured yet (`apiToken` blank):
 *   - Falls back to [ApiTransport.TAILSCALE] so existing installs keep working until configured.
 */
class ApiTransportManager(
    private val prefs: AppPrefs,
    private val probeClient: OkHttpClient,
    context: Context? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val vpnDetector: (() -> Boolean)? = null,
    private val probeTimeoutMs: Long = TAILSCALE_PROBE_TIMEOUT_MS,
    private val autoReprobeDelayMs: Long = TAILSCALE_AUTO_REPROBE_DELAY_MS,
) {
    private val connectivityManager: ConnectivityManager? =
        context?.applicationContext?.getSystemService(ConnectivityManager::class.java)

    private val _activeTransport = MutableStateFlow(
        initialTransport(prefs.current.value, vpnActive = isVpnActive()),
    )
    val activeTransport: StateFlow<ApiTransport> = _activeTransport.asStateFlow()

    private val probeLock = Any()
    private var probeJob: Job? = null
    private var autoReprobeJob: Job? = null
    private var networkEventDebounceJob: Job? = null
    private val consecutiveTailscaleFailures = AtomicInteger(0)

    private val configuredProbeClient: OkHttpClient by lazy {
        probeClient.newBuilder()
            .connectTimeout(probeTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(probeTimeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(probeTimeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(probeTimeoutMs, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    @Volatile
    private var lastVpnActive: Boolean? = null

    @Volatile
    private var lastNetworkHandle: Long? = null

    private val started = AtomicBoolean(false)
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    init {
        start()
    }

    private fun start() {
        if (!started.compareAndSet(false, true)) return

        registerNetworkCallback()

        scope.launch {
            prefs.snapshots
                .map { ConfigKey(it.serverUrl, it.apiUrl, it.isPublicApiConfigured, it.isMemberSession) }
                .distinctUntilChanged()
                .collect { key ->
                    onConfigChanged(key)
                }
        }
    }

    private fun registerNetworkCallback() {
        val cm = connectivityManager ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                onNetworkEvent(
                    networkHandle = runCatching { network.networkHandle }.getOrNull(),
                    forceProbeIfVpn = true,
                    directVpnHint = null,
                )
            }

            override fun onLost(network: Network) {
                onNetworkEvent(
                    networkHandle = null,
                    forceProbeIfVpn = false,
                    directVpnHint = null,
                )
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                val handle = runCatching { network.networkHandle }.getOrNull()
                val hasVpn = networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                // Fast-path: ignore noisy RSSI/bandwidth updates on non-VPN networks when not on Tailscale
                if (!hasVpn && lastVpnActive == false && (handle == null || handle == lastNetworkHandle)) {
                    return
                }
                val tailscaleActive = if (hasVpn) isVpnActive() else false
                if (lastVpnActive == tailscaleActive && (handle == null || handle == lastNetworkHandle)) {
                    return
                }
                scheduleDebouncedNetworkEvent(networkHandle = handle, directVpnHint = null)
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                val handle = runCatching { network.networkHandle }.getOrNull()
                val isTailscaleLink = hasTailscaleLinkSignature(
                    dnsHosts = linkProperties.dnsServers.mapNotNull { it.hostAddress },
                    linkAddresses = linkProperties.linkAddresses.mapNotNull { it.address },
                    domains = linkProperties.domains,
                )
                if (isTailscaleLink && lastVpnActive == true && (handle == null || handle == lastNetworkHandle)) {
                    return
                }
                if (!isTailscaleLink && lastVpnActive == false && (handle == null || handle == lastNetworkHandle)) {
                    return
                }
                scheduleDebouncedNetworkEvent(
                    networkHandle = handle,
                    directVpnHint = if (isTailscaleLink) true else null,
                )
            }
        }
        networkCallback = cb
        runCatching { cm.registerDefaultNetworkCallback(cb) }
    }

    /** Returns true when Tailscale (or any active VPN) is present according to [ConnectivityManager]. */
    fun isVpnActive(): Boolean {
        val custom = vpnDetector
        if (custom != null) return custom()
        return detectTailscaleVpnActive(connectivityManager)
    }

    /**
     * Resolves the effective transport for a given [snapshot], honoring fallback to Tailscale
     * whenever the public API is not yet configured.
     */
    fun resolveTransport(snapshot: AppPrefsSnapshot = prefs.current.value): ApiTransport {
        if (!snapshot.isPublicApiConfigured) return ApiTransport.TAILSCALE
        return _activeTransport.value
    }

    /**
     * Called by [PcApiClient] whenever an API call over [ApiTransport.TAILSCALE] fails with a
     * network/connection error (`statusCode == 0`).
     *
     * - If the Tailscale VPN is no longer active, demotes immediately to [ApiTransport.CLOUDFLARE].
     * - While the VPN is still active, tolerates a single transient socket/read error and demotes
     *   only after [TAILSCALE_DEMOTE_FAILURE_THRESHOLD] (2) consecutive failures, then schedules
     *   a one-shot [autoReprobeDelayMs] (10 s) reprobe back to Tailscale.
     */
    fun reportTailscaleFailure() {
        val snap = prefs.current.value
        if (!snap.isPublicApiConfigured) return
        val vpn = isVpnActive()
        lastVpnActive = vpn
        if (!vpn) {
            consecutiveTailscaleFailures.set(0)
            cancelProbe()
            _activeTransport.value = ApiTransport.CLOUDFLARE
            return
        }
        val failures = consecutiveTailscaleFailures.incrementAndGet()
        if (failures >= TAILSCALE_DEMOTE_FAILURE_THRESHOLD) {
            consecutiveTailscaleFailures.set(0)
            cancelProbe()
            _activeTransport.value = ApiTransport.CLOUDFLARE
            scheduleAutoReprobe(snap.serverUrl)
        }
    }

    /** Triggers a single one-shot transport re-evaluation (e.g. after saving Settings). */
    fun reprobeNow() {
        val snap = prefs.current.value
        consecutiveTailscaleFailures.set(0)
        if (!snap.isPublicApiConfigured) {
            cancelProbe()
            _activeTransport.value = ApiTransport.TAILSCALE
            return
        }
        _activeTransport.value = ApiTransport.CLOUDFLARE
        val vpn = isVpnActive()
        lastVpnActive = vpn
        if (vpn) {
            launchTailscaleProbe(snap.serverUrl)
        } else {
            cancelProbe()
        }
    }

    /**
     * Re-probes Tailscale when VPN is active and transport is still on [ApiTransport.CLOUDFLARE],
     * without resetting an already-promoted [ApiTransport.TAILSCALE] session.
     */
    fun reprobeIfVpnActive() {
        val snap = prefs.current.value
        if (!snap.isPublicApiConfigured) {
            _activeTransport.value = ApiTransport.TAILSCALE
            return
        }
        if (_activeTransport.value == ApiTransport.TAILSCALE) return
        val vpn = isVpnActive()
        lastVpnActive = vpn
        if (vpn) {
            launchTailscaleProbe(snap.serverUrl)
        }
    }

    /**
     * Opportunistically promotes transport to [ApiTransport.TAILSCALE] after a direct
     * Tailscale request succeeds and clears any accumulated transient failure count.
     */
    fun markTailscaleReachable() {
        consecutiveTailscaleFailures.set(0)
        cancelAutoReprobe()
        val snap = prefs.current.value
        if (!snap.isPublicApiConfigured) return
        if (_activeTransport.value != ApiTransport.TAILSCALE) {
            _activeTransport.value = ApiTransport.TAILSCALE
        }
    }

    fun close() {
        cancelProbe()
        val cm = connectivityManager
        val cb = networkCallback
        if (cm != null && cb != null) {
            runCatching { cm.unregisterNetworkCallback(cb) }
        }
        networkCallback = null
    }

    private fun onConfigChanged(key: ConfigKey) {
        if (!key.publicApiConfigured) {
            cancelProbe()
            _activeTransport.value = ApiTransport.TAILSCALE
            return
        }
        val vpn = isVpnActive()
        lastVpnActive = vpn
        if (vpn && key.serverUrl.isNotBlank()) {
            if (key.isMemberSession) {
                // Member sessions start on Cloudflare apiUrl and only promote to Tailscale
                // after the authenticated /pc/api/info probe succeeds.
                _activeTransport.value = ApiTransport.CLOUDFLARE
            } else {
                // Optimistic Tailscale-first for admin when Tailscale VPN is already active to
                // avoid Cloudflare SSE churn. Any connection error immediately flips back to
                // Cloudflare via reportTailscaleFailure().
                _activeTransport.value = ApiTransport.TAILSCALE
            }
            launchTailscaleProbe(key.serverUrl)
        } else {
            _activeTransport.value = ApiTransport.CLOUDFLARE
            cancelProbe()
        }
    }

    private fun scheduleDebouncedNetworkEvent(networkHandle: Long?, directVpnHint: Boolean?) {
        synchronized(probeLock) {
            networkEventDebounceJob?.cancel()
            networkEventDebounceJob = scope.launch {
                delay(NETWORK_CALLBACK_DEBOUNCE_MS)
                onNetworkEvent(
                    networkHandle = networkHandle,
                    forceProbeIfVpn = false,
                    directVpnHint = directVpnHint,
                )
            }
        }
    }

    private fun onNetworkEvent(
        networkHandle: Long?,
        forceProbeIfVpn: Boolean,
        directVpnHint: Boolean? = null,
    ) {
        val snap = prefs.current.value
        if (!snap.isPublicApiConfigured) {
            _activeTransport.value = ApiTransport.TAILSCALE
            return
        }
        val vpn = directVpnHint ?: isVpnActive()
        val prevVpn = lastVpnActive
        val prevHandle = lastNetworkHandle
        lastVpnActive = vpn
        if (networkHandle != null) {
            lastNetworkHandle = networkHandle
        }

        if (!vpn) {
            // VPN dropped -> immediately switch back to Cloudflare with zero delay.
            consecutiveTailscaleFailures.set(0)
            cancelProbe()
            _activeTransport.value = ApiTransport.CLOUDFLARE
            return
        }

        // VPN is active: probe once if VPN just became active or default network switched while on Cloudflare.
        val vpnJustActivated = prevVpn != true
        val networkSwitched = forceProbeIfVpn && networkHandle != null && networkHandle != prevHandle
        if (vpnJustActivated || (networkSwitched && _activeTransport.value == ApiTransport.CLOUDFLARE)) {
            consecutiveTailscaleFailures.set(0)
            launchTailscaleProbe(snap.serverUrl)
        }
    }

    private fun launchTailscaleProbe(serverUrl: String, allowAutoReprobeOnFail: Boolean = true) {
        val cleanServer = serverUrl.trim().trimEnd('/')
        if (cleanServer.isEmpty()) return
        synchronized(probeLock) {
            probeJob?.cancel()
            autoReprobeJob?.cancel()
            autoReprobeJob = null
            probeJob = scope.launch {
                val ok = probeTailscaleOnce(cleanServer)
                if (ok && prefs.current.value.isPublicApiConfigured && isVpnActive()) {
                    consecutiveTailscaleFailures.set(0)
                    _activeTransport.value = ApiTransport.TAILSCALE
                } else if (!ok && prefs.current.value.isPublicApiConfigured) {
                    _activeTransport.value = ApiTransport.CLOUDFLARE
                    if (allowAutoReprobeOnFail && isVpnActive()) {
                        scheduleAutoReprobe(cleanServer)
                    }
                }
            }
        }
    }

    private fun scheduleAutoReprobe(serverUrl: String) {
        val cleanServer = serverUrl.trim().trimEnd('/')
        if (cleanServer.isEmpty() || autoReprobeDelayMs <= 0L) return
        synchronized(probeLock) {
            autoReprobeJob?.cancel()
            autoReprobeJob = scope.launch {
                delay(autoReprobeDelayMs)
                val snap = prefs.current.value
                if (!snap.isPublicApiConfigured) return@launch
                if (_activeTransport.value == ApiTransport.TAILSCALE) return@launch
                if (!isVpnActive()) return@launch
                val ok = probeTailscaleOnce(cleanServer)
                if (ok && prefs.current.value.isPublicApiConfigured && isVpnActive()) {
                    consecutiveTailscaleFailures.set(0)
                    _activeTransport.value = ApiTransport.TAILSCALE
                }
            }
        }
    }

    private fun cancelAutoReprobe() {
        synchronized(probeLock) {
            autoReprobeJob?.cancel()
            autoReprobeJob = null
        }
    }

    private fun cancelProbe() {
        synchronized(probeLock) {
            probeJob?.cancel()
            probeJob = null
            autoReprobeJob?.cancel()
            autoReprobeJob = null
            networkEventDebounceJob?.cancel()
            networkEventDebounceJob = null
        }
    }

    private fun probeTailscaleOnce(serverUrl: String): Boolean {
        return try {
            val reqBuilder = Request.Builder()
                .url("$serverUrl/pc/api/info")
                .get()
                .header("Accept", "application/json")
                .header("User-Agent", PcApiClient.USER_AGENT)
            val userTok = prefs.current.value.userToken.trim()
            if (userTok.isNotEmpty()) {
                reqBuilder.header("Authorization", "Bearer $userTok")
            }
            configuredProbeClient.newCall(reqBuilder.build()).execute().use { resp ->
                resp.code == 200
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    private data class ConfigKey(
        val serverUrl: String,
        val apiUrl: String,
        val publicApiConfigured: Boolean,
        val isMemberSession: Boolean,
    )

    companion object {
        const val TAILSCALE_PROBE_TIMEOUT_MS = 1_500L
        const val TAILSCALE_DEMOTE_FAILURE_THRESHOLD = 2
        const val TAILSCALE_AUTO_REPROBE_DELAY_MS = 10_000L
        const val NETWORK_CALLBACK_DEBOUNCE_MS = 300L
        const val TAILSCALE_MAGIC_DNS = "100.100.100.100"

        internal fun initialTransport(
            snapshot: AppPrefsSnapshot,
            vpnActive: Boolean = false,
        ): ApiTransport =
            if (!snapshot.isPublicApiConfigured ||
                (!snapshot.isMemberSession && vpnActive && snapshot.serverUrl.isNotBlank())
            ) {
                ApiTransport.TAILSCALE
            } else {
                ApiTransport.CLOUDFLARE
            }

        /**
         * Returns true if [address] belongs to Tailscale's CGNAT IPv4 range (`100.64.0.0/10`)
         * or Tailscale's IPv6 ULA prefix (`fd7a:115c:a1e0::/48`).
         */
        internal fun isTailscaleAddress(address: InetAddress?): Boolean {
            if (address == null) return false
            val bytes = address.address ?: return false
            if (bytes.size == 4) {
                val first = bytes[0].toInt() and 0xFF
                val second = bytes[1].toInt() and 0xFF
                return first == 100 && (second and 0xC0) == 64
            }
            if (bytes.size == 16) {
                return (bytes[0].toInt() and 0xFF) == 0xFD &&
                    (bytes[1].toInt() and 0xFF) == 0x7A &&
                    (bytes[2].toInt() and 0xFF) == 0x11 &&
                    (bytes[3].toInt() and 0xFF) == 0x5C &&
                    (bytes[4].toInt() and 0xFF) == 0xA1 &&
                    (bytes[5].toInt() and 0xFF) == 0xE0
            }
            return false
        }

        /**
         * Returns true if a network's DNS servers, link addresses, or search domains match a
         * Tailscale interface rather than an unrelated VPN (AdGuard, WARP, ProtonVPN, etc.).
         */
        internal fun hasTailscaleLinkSignature(
            dnsHosts: Iterable<String>,
            linkAddresses: Iterable<InetAddress>,
            domains: String? = null,
        ): Boolean {
            if (dnsHosts.any { it == TAILSCALE_MAGIC_DNS }) return true
            if (linkAddresses.any { isTailscaleAddress(it) }) return true
            if (domains?.lowercase()?.contains(".ts.net") == true) return true
            return false
        }

        /**
         * Synchronously inspects active Android networks for Tailscale VPN presence
         * (MagicDNS `100.100.100.100`, CGNAT `100.64.0.0/10` / `fd7a:115c:a1e0::/48` interface
         * address, or `.ts.net` search domain). Ignores non-Tailscale VPNs.
         */
        fun detectTailscaleVpnActive(cm: ConnectivityManager?): Boolean {
            if (cm == null) return false
            val networks = buildList {
                cm.activeNetwork?.let { add(it) }
                @Suppress("DEPRECATION")
                runCatching { cm.allNetworks }.getOrNull()?.forEach { net ->
                    if (net !in this) add(net)
                }
            }
            for (net in networks) {
                val lp = runCatching { cm.getLinkProperties(net) }.getOrNull() ?: continue
                val dnsHosts = lp.dnsServers.mapNotNull { it.hostAddress }
                val addrs = lp.linkAddresses.mapNotNull { it.address }
                if (hasTailscaleLinkSignature(dnsHosts, addrs, lp.domains)) {
                    return true
                }
            }
            return false
        }
    }
}
