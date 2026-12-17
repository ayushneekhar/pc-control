package com.neekhar.watch.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.neekhar.pccontrol.core.network.ApiResult
import com.neekhar.pccontrol.core.network.ApiTransport
import com.neekhar.pccontrol.core.platform.ApkRelease
import com.neekhar.pccontrol.core.platform.ApkUpdateLogic
import com.neekhar.pccontrol.core.platform.ApkUpdateState
import com.neekhar.pccontrol.core.storage.AppPrefs
import com.neekhar.pccontrol.core.storage.AppPrefsSnapshot
import com.neekhar.pccontrol.core.theme.ThemeMode
import com.neekhar.pccontrol.feature.watch.downloads.WatchDownloadProfile
import com.neekhar.watch.WatchAppConfig
import com.neekhar.watch.WatchContainer
import com.neekhar.watch.WatchInfoResponse
import com.neekhar.watch.WatchPublicConfigResponse
import com.neekhar.watch.WatchPushStatusResponse
import com.neekhar.watch.platform.WatchPushRegisterResult
import com.neekhar.watch.platform.WatchPushStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URLEncoder

data class WatchAccountUiState(
    val activeTransport: ApiTransport = ApiTransport.TAILSCALE,
    val serverUrlInput: String = "",
    val apiUrlInput: String = AppPrefs.DEFAULT_API_URL,
    val apiTokenInput: String = "",
    val cfAccessClientIdInput: String = "",
    val cfAccessClientSecretInput: String = "",
    val savedServerUrl: String = "",
    val savedApiUrl: String = AppPrefs.DEFAULT_API_URL,
    val savedApiToken: String = "",
    val savedCfAccessClientId: String = "",
    val savedCfAccessClientSecret: String = "",
    val serverHost: String? = null,
    val serverVersion: String? = null,
    val connectionTesting: Boolean = false,
    val connectionError: String? = null,
    val publicApiSyncing: Boolean = false,
    val publicApiTesting: Boolean = false,
    val publicApiNotice: String? = null,
    val publicApiError: String? = null,
    val downloadProfile: WatchDownloadProfile = WatchDownloadProfile.P1080,
    val smartDownloadsEnabled: Boolean = false,
    val themeMode: ThemeMode = ThemeMode.Dark,
    val currentVersionName: String = "",
    val currentVersionCode: Int = 0,
    val latestRelease: ApkRelease? = null,
    val updateChecking: Boolean = false,
    val updateError: String? = null,
    val updateCheckedOnce: Boolean = false,
    val apkUpdateState: ApkUpdateState = ApkUpdateState.Idle,
    val pushStatus: WatchPushStatus = WatchPushStatus(
        available = false,
        token = null,
        error = null,
        notificationsEnabled = true,
    ),
    val pushServerRegistered: Boolean? = null,
    val pushBusy: Boolean = false,
    val signingOut: Boolean = false,
) {
    val connectionDirty: Boolean
        get() = serverUrlInput.trim().trimEnd('/') != savedServerUrl ||
            apiUrlInput.trim().trimEnd('/') != savedApiUrl ||
            apiTokenInput.trim() != savedApiToken ||
            cfAccessClientIdInput.trim() != savedCfAccessClientId ||
            cfAccessClientSecretInput.trim() != savedCfAccessClientSecret

    val publicApiConfigured: Boolean
        get() = savedApiUrl.isNotBlank() && savedApiToken.isNotBlank()

    val hasNewerApk: Boolean
        get() {
            val rel = latestRelease ?: return false
            return ApkUpdateLogic.isNewerRelease(
                currentVersionName = currentVersionName,
                currentVersionCode = currentVersionCode.toLong(),
                remote = rel,
            )
        }
}

/**
 * ViewModel for [WatchAccountScreen] and [WatchConnectionScreen].
 */
class WatchAccountViewModel(
    private val container: WatchContainer,
    private val appContext: android.content.Context,
) : ViewModel() {

    private val api = container.apiClient
    private val prefs = container.prefs
    private val apkUpdater = container.apkUpdater

    private val _uiState = MutableStateFlow(
        WatchAccountUiState(
            activeTransport = api.activeTransport.value,
            serverUrlInput = prefs.current.value.serverUrl,
            apiUrlInput = prefs.current.value.apiUrl,
            apiTokenInput = prefs.current.value.apiToken,
            cfAccessClientIdInput = prefs.current.value.cfAccessClientId,
            cfAccessClientSecretInput = prefs.current.value.cfAccessClientSecret,
            savedServerUrl = prefs.current.value.serverUrl,
            savedApiUrl = prefs.current.value.apiUrl,
            savedApiToken = prefs.current.value.apiToken,
            savedCfAccessClientId = prefs.current.value.cfAccessClientId,
            savedCfAccessClientSecret = prefs.current.value.cfAccessClientSecret,
            downloadProfile = WatchDownloadProfile.fromWire(prefs.current.value.watchDownloadProfile),
            smartDownloadsEnabled = prefs.current.value.smartDownloadsEnabled,
            themeMode = prefs.current.value.themeMode,
            apkUpdateState = apkUpdater.state.value,
        ),
    )
    val uiState: StateFlow<WatchAccountUiState> = _uiState.asStateFlow()

    private var refreshJob: Job? = null

    init {
        viewModelScope.launch {
            val (verName, verCode) = withContext(Dispatchers.IO) { apkUpdater.installedVersion() }
            val pushSt = withContext(Dispatchers.IO) {
                mergePushStatus(container.pushManager.status(appContext), prefs.current.value)
            }
            _uiState.update {
                it.copy(
                    currentVersionName = verName,
                    currentVersionCode = verCode.toInt(),
                    pushStatus = pushSt,
                )
            }
        }
        viewModelScope.launch {
            prefs.snapshots.collect { snap ->
                val mergedPush = withContext(Dispatchers.IO) {
                    mergePushStatus(container.pushManager.status(appContext), snap)
                }
                _uiState.update { cur ->
                    val syncInputs = !cur.connectionDirty
                    cur.copy(
                        serverUrlInput = if (syncInputs) snap.serverUrl else cur.serverUrlInput,
                        apiUrlInput = if (syncInputs) snap.apiUrl else cur.apiUrlInput,
                        apiTokenInput = if (syncInputs) snap.apiToken else cur.apiTokenInput,
                        cfAccessClientIdInput = if (syncInputs) snap.cfAccessClientId else cur.cfAccessClientIdInput,
                        cfAccessClientSecretInput = if (syncInputs) snap.cfAccessClientSecret else cur.cfAccessClientSecretInput,
                        savedServerUrl = snap.serverUrl,
                        savedApiUrl = snap.apiUrl,
                        savedApiToken = snap.apiToken,
                        savedCfAccessClientId = snap.cfAccessClientId,
                        savedCfAccessClientSecret = snap.cfAccessClientSecret,
                        downloadProfile = WatchDownloadProfile.fromWire(snap.watchDownloadProfile),
                        smartDownloadsEnabled = snap.smartDownloadsEnabled,
                        themeMode = snap.themeMode,
                        pushStatus = mergedPush,
                    )
                }
            }
        }
        viewModelScope.launch {
            api.activeTransport.collect { transport ->
                _uiState.update { it.copy(activeTransport = transport) }
            }
        }
        viewModelScope.launch {
            apkUpdater.state.collect { st ->
                _uiState.update { cur ->
                    val nextLatest = when (st) {
                        is ApkUpdateState.UpdateAvailable -> st.release
                        is ApkUpdateState.UpToDate -> st.latest
                        else -> cur.latestRelease
                    }
                    cur.copy(apkUpdateState = st, latestRelease = nextLatest)
                }
            }
        }
    }

    fun onScreenResume() {
        if (refreshJob?.isActive == true) return
        refreshJob = viewModelScope.launch {
            loadWatchInfo(refreshRemote = false)
            refreshPushStatus()
        }
    }

    fun onServerUrlChange(v: String) = _uiState.update { it.copy(serverUrlInput = v) }
    fun onApiUrlChange(v: String) = _uiState.update { it.copy(apiUrlInput = v) }
    fun onApiTokenChange(v: String) = _uiState.update { it.copy(apiTokenInput = v) }
    fun onCfAccessClientIdChange(v: String) = _uiState.update { it.copy(cfAccessClientIdInput = v) }
    fun onCfAccessClientSecretChange(v: String) = _uiState.update { it.copy(cfAccessClientSecretInput = v) }

    fun setDownloadProfile(profile: WatchDownloadProfile) {
        _uiState.update { it.copy(downloadProfile = profile) }
        viewModelScope.launch { prefs.setWatchDownloadProfile(profile.wire) }
    }

    fun setThemeMode(mode: ThemeMode) {
        _uiState.update { it.copy(themeMode = mode) }
        viewModelScope.launch { prefs.setThemeMode(mode) }
    }

    fun saveConnection(onAuthRefreshed: (() -> Unit)? = null) {
        val cleanServer = _uiState.value.serverUrlInput.trim().trimEnd('/')
        val cleanApiUrl = AppPrefs.normalizeApiUrl(_uiState.value.apiUrlInput)
        val cleanApiToken = _uiState.value.apiTokenInput.trim()
        val cleanCfId = _uiState.value.cfAccessClientIdInput.trim()
        val cleanCfSecret = _uiState.value.cfAccessClientSecretInput.trim()

        if (!cleanServer.startsWith("https://") && !cleanServer.startsWith("http://")) {
            _uiState.update { it.copy(connectionError = "Tailscale server URL must start with https:// or http://") }
            return
        }
        if (!cleanApiUrl.startsWith("https://") && !cleanApiUrl.startsWith("http://")) {
            _uiState.update { it.copy(publicApiError = "Public API URL must start with https:// or http://") }
            return
        }

        _uiState.update {
            it.copy(
                serverUrlInput = cleanServer,
                apiUrlInput = cleanApiUrl,
                apiTokenInput = cleanApiToken,
                cfAccessClientIdInput = cleanCfId,
                cfAccessClientSecretInput = cleanCfSecret,
                savedServerUrl = cleanServer,
                savedApiUrl = cleanApiUrl,
                savedApiToken = cleanApiToken,
                savedCfAccessClientId = cleanCfId,
                savedCfAccessClientSecret = cleanCfSecret,
                connectionError = null,
                publicApiError = null,
                publicApiNotice = "Saved connection settings.",
            )
        }
        viewModelScope.launch {
            prefs.setServerUrl(cleanServer)
            prefs.setPublicApiConfig(
                rawUrl = cleanApiUrl,
                rawApiToken = cleanApiToken,
                rawCfClientId = cleanCfId,
                rawCfClientSecret = cleanCfSecret,
            )
            api.reprobeTransport()
            val session = container.authSessionManager.refreshSession()
            loadWatchInfo(refreshRemote = false)
            if (session.isAuthenticated) {
                onAuthRefreshed?.invoke()
            }
        }
    }

    /**
     * Fetches `GET /pc/api/public-config` over Tailscale and populates + saves all Cloudflare Public
     * API credentials in one tap, then immediately refreshes the auth session.
     */
    fun syncPublicApiFromTailscale(onAuthenticated: (() -> Unit)? = null) {
        if (_uiState.value.publicApiSyncing) return
        val cleanServer = _uiState.value.serverUrlInput.trim().trimEnd('/')
        if (!cleanServer.startsWith("https://") && !cleanServer.startsWith("http://")) {
            _uiState.update {
                it.copy(publicApiError = "Set a valid Tailscale server URL first.", publicApiNotice = null)
            }
            return
        }
        _uiState.update {
            it.copy(publicApiSyncing = true, publicApiError = null, publicApiNotice = null)
        }
        viewModelScope.launch {
            if (cleanServer != prefs.current.value.serverUrl) {
                prefs.setServerUrl(cleanServer)
            }
            when (
                val res = api.getJson<WatchPublicConfigResponse>(
                    pathOrUrl = "/pc/api/public-config",
                    timeoutMs = 8_000L,
                    forceTailscale = true,
                )
            ) {
                is ApiResult.Success -> {
                    val cfg = res.data
                    val syncedUrl = AppPrefs.normalizeApiUrl(cfg.apiUrl)
                    val syncedToken = cfg.apiToken.trim()
                    val syncedCfId = cfg.cfAccessClientId.trim()
                    val syncedCfSecret = cfg.cfAccessClientSecret.trim()

                    if (syncedToken.isEmpty()) {
                        _uiState.update {
                            it.copy(
                                publicApiSyncing = false,
                                publicApiError = "Server has no api-token configured yet.",
                            )
                        }
                        return@launch
                    }

                    prefs.setPublicApiConfig(
                        rawUrl = syncedUrl,
                        rawApiToken = syncedToken,
                        rawCfClientId = syncedCfId,
                        rawCfClientSecret = syncedCfSecret,
                    )
                    api.reprobeTransport()
                    val nextSession = container.authSessionManager.refreshSession()
                    _uiState.update {
                        it.copy(
                            serverUrlInput = cleanServer,
                            savedServerUrl = cleanServer,
                            apiUrlInput = syncedUrl,
                            apiTokenInput = syncedToken,
                            cfAccessClientIdInput = syncedCfId,
                            cfAccessClientSecretInput = syncedCfSecret,
                            savedApiUrl = syncedUrl,
                            savedApiToken = syncedToken,
                            savedCfAccessClientId = syncedCfId,
                            savedCfAccessClientSecret = syncedCfSecret,
                            publicApiSyncing = false,
                            publicApiError = null,
                            publicApiNotice = "Synced public API & Cloudflare Access config from Tailscale.",
                        )
                    }
                    loadWatchInfo(refreshRemote = false)
                    if (nextSession.isAuthenticated) {
                        onAuthenticated?.invoke()
                    }
                }
                is ApiResult.Error -> {
                    val hint = when (res.statusCode) {
                        0 -> "Connect Tailscale on this device to auto-sync credentials from the server."
                        403 -> "Tailscale auto-sync is available for admin sessions; use your username & password or invite link."
                        else -> res.message
                    }
                    _uiState.update {
                        it.copy(
                            publicApiSyncing = false,
                            publicApiError = "Sync failed: $hint",
                            publicApiNotice = null,
                        )
                    }
                }
            }
        }
    }

    fun testConnection() {
        if (_uiState.value.connectionTesting) return
        viewModelScope.launch {
            _uiState.update { it.copy(connectionTesting = true, connectionError = null) }
            api.reprobeTransport()
            loadWatchInfo(refreshRemote = false)
            _uiState.update { it.copy(connectionTesting = false) }
        }
    }

    fun testPublicApi() {
        if (_uiState.value.publicApiTesting) return
        val cleanUrl = AppPrefs.normalizeApiUrl(_uiState.value.apiUrlInput)
        val cleanTok = _uiState.value.apiTokenInput.trim().ifBlank { prefs.current.value.activeBearerToken }
        val cleanCfId = _uiState.value.cfAccessClientIdInput.trim()
        val cleanCfSecret = _uiState.value.cfAccessClientSecretInput.trim()

        if (cleanTok.isEmpty()) {
            _uiState.update { it.copy(publicApiError = "Enter an API token or sign in first.", publicApiNotice = null) }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(publicApiTesting = true, publicApiError = null, publicApiNotice = null) }
            val headers = buildMap {
                put("Authorization", "Bearer $cleanTok")
                if (cleanCfId.isNotEmpty()) put("CF-Access-Client-Id", cleanCfId)
                if (cleanCfSecret.isNotEmpty()) put("CF-Access-Client-Secret", cleanCfSecret)
            }
            when (
                val res = api.getJson<WatchInfoResponse>(
                    pathOrUrl = "$cleanUrl${WatchAppConfig.WATCH_INFO_PATH}",
                    headers = headers,
                    timeoutMs = 10_000L,
                )
            ) {
                is ApiResult.Success -> {
                    val host = res.data.host.ifBlank { "server" }
                    _uiState.update {
                        it.copy(
                            publicApiTesting = false,
                            publicApiError = null,
                            publicApiNotice = "Connected to $host over Public API.",
                            serverHost = res.data.host.takeIf { h -> h.isNotBlank() } ?: it.serverHost,
                        )
                    }
                }
                is ApiResult.Error -> {
                    _uiState.update {
                        it.copy(
                            publicApiTesting = false,
                            publicApiError = res.message.ifBlank { "Public API test failed (HTTP ${res.statusCode})." },
                            publicApiNotice = null,
                        )
                    }
                }
            }
        }
    }

    fun checkForUpdates() {
        if (_uiState.value.updateChecking) return
        viewModelScope.launch {
            _uiState.update { it.copy(updateChecking = true, updateError = null) }
            val serverMatched = loadWatchInfo(refreshRemote = true)
            if (serverMatched != null) {
                _uiState.update {
                    it.copy(
                        latestRelease = serverMatched,
                        updateChecking = false,
                        updateError = null,
                        updateCheckedOnce = true,
                    )
                }
                return@launch
            }
            // Fallback directly to ApkUpdater (GitHub Releases filtered strictly by tagPrefix="watch-v" + neekhar-watch.apk)
            val serverUrl = prefs.awaitLoaded().serverUrl
            val fallback = apkUpdater.checkForUpdate(serverUrl)
            fallback.fold(
                onSuccess = { check ->
                    _uiState.update {
                        it.copy(
                            latestRelease = check.release,
                            updateChecking = false,
                            updateError = null,
                            updateCheckedOnce = true,
                        )
                    }
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(
                            updateChecking = false,
                            updateError = err.message ?: "No published Watch release found yet.",
                            updateCheckedOnce = true,
                        )
                    }
                },
            )
        }
    }

    fun installLatestApk() {
        val release = _uiState.value.latestRelease
        val url = release?.downloadUrl?.takeIf { it.isNotBlank() }
            ?: api.resolveUrl(WatchAppConfig.WATCH_APK_PATH)
        container.downloadAndInstallApk(apkUrl = url, releaseOverride = release)
    }

    fun retryPushRegistration() {
        if (_uiState.value.pushBusy) return
        viewModelScope.launch {
            _uiState.update { it.copy(pushBusy = true) }
            try {
                container.registerPushToken()
                refreshPushStatus()
            } finally {
                _uiState.update { it.copy(pushBusy = false) }
            }
        }
    }

    fun openNotificationSettings() {
        container.pushManager.openNotificationSettings(appContext)
    }

    fun signOut(onSignedOut: () -> Unit = {}) {
        if (_uiState.value.signingOut) return
        viewModelScope.launch {
            _uiState.update { it.copy(signingOut = true) }
            try {
                container.authSessionManager.logout()
                onSignedOut()
            } finally {
                _uiState.update { it.copy(signingOut = false) }
            }
        }
    }

    private suspend fun loadWatchInfo(refreshRemote: Boolean): ApkRelease? {
        val path = if (refreshRemote) {
            "${WatchAppConfig.WATCH_INFO_PATH}?refresh=1"
        } else {
            WatchAppConfig.WATCH_INFO_PATH
        }
        return when (val res = api.getJson<WatchInfoResponse>(pathOrUrl = path, timeoutMs = 10_000L)) {
            is ApiResult.Success -> {
                val mapped = res.data.latest?.toApkRelease()
                _uiState.update { cur ->
                    cur.copy(
                        serverHost = res.data.host.takeIf { it.isNotBlank() } ?: cur.serverHost,
                        serverVersion = res.data.serverVersion.takeIf { it.isNotBlank() } ?: cur.serverVersion,
                        connectionError = null,
                        latestRelease = mapped ?: cur.latestRelease,
                    )
                }
                mapped
            }
            is ApiResult.Error -> {
                _uiState.update { it.copy(connectionError = res.message) }
                null
            }
        }
    }

    private suspend fun refreshPushStatus() {
        val snap = prefs.awaitLoaded()
        val st = withContext(Dispatchers.IO) {
            mergePushStatus(container.pushManager.status(appContext), snap)
        }
        _uiState.update { it.copy(pushStatus = st) }
        val token = st.token?.takeIf { it.isNotBlank() }
        if (!st.available || snap.isMemberSession || token == null) {
            _uiState.update { it.copy(pushServerRegistered = null) }
            return
        }
        val encoded = withContext(Dispatchers.IO) { URLEncoder.encode(token, "UTF-8") }
        when (val res = api.getJson<WatchPushStatusResponse>("/pc/api/push/status?token=$encoded")) {
            is ApiResult.Success -> _uiState.update { it.copy(pushServerRegistered = res.data.registered) }
            is ApiResult.Error -> _uiState.update { it.copy(pushServerRegistered = null) }
        }
    }

    private fun mergePushStatus(platform: WatchPushStatus, snap: AppPrefsSnapshot): WatchPushStatus {
        val token = platform.token?.takeIf { it.isNotBlank() } ?: snap.pushToken?.takeIf { it.isNotBlank() }
        val error = if (token != null) {
            null
        } else {
            platform.error?.takeIf { it.isNotBlank() } ?: snap.pushError?.takeIf { it.isNotBlank() }
        }
        return platform.copy(token = token, error = error)
    }
}
