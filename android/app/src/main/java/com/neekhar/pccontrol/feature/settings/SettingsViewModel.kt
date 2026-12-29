package com.neekhar.pccontrol.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.neekhar.pccontrol.core.network.ApiResult
import com.neekhar.pccontrol.core.network.ApiTransport
import com.neekhar.pccontrol.core.network.PcApiClient
import com.neekhar.pccontrol.core.platform.ApkUpdateState
import com.neekhar.pccontrol.core.platform.SmsFilter
import com.neekhar.pccontrol.core.platform.SmsServerStatus
import com.neekhar.pccontrol.core.storage.AppPrefs
import com.neekhar.pccontrol.core.storage.AppPrefsSnapshot
import com.neekhar.pccontrol.core.storage.LocalCache
import com.neekhar.pccontrol.feature.home.CatCamState
import com.neekhar.pccontrol.feature.home.CatCamToggleRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URLEncoder

data class SettingsUiState(
    // Agent summary
    val agentSummary: AgentSummaryState? = null,
    // Connection & Public API (Cloudflare)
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
    val serverInfo: ServerInfo? = null,
    val whoAmI: String? = null,
    val whoAmIAuth: String? = null,
    val connectionTesting: Boolean = false,
    val connectionError: String? = null,
    val publicApiSyncing: Boolean = false,
    val publicApiTesting: Boolean = false,
    val publicApiNotice: String? = null,
    val publicApiError: String? = null,
    // PC Controls: VPN
    val vpnState: VpnState? = null,
    val vpnPending: Boolean? = null,
    val vpnBusy: Boolean = false,
    val vpnError: String? = null,
    // PC Controls: Keyboard lock
    val kbdLockState: KbdLockState? = null,
    val kbdLockPending: Boolean? = null,
    val kbdLockBusy: Boolean = false,
    val kbdLockError: String? = null,
    // PC Controls: Cat Cams (controls stack + visibility on Home)
    val catCamState: CatCamState? = null,
    val catCamPending: Boolean? = null,
    val catCamBusy: Boolean = false,
    val catCamError: String? = null,
    // PC Controls: Keyring
    val keyringStatus: KeyringStatus? = null,
    val keyringVaultSupported: Boolean = false,
    val keyringHasSaved: Boolean = false,
    val keyringBusy: Boolean = false,
    val keyringError: String? = null,
    val keyringNotice: String? = null,
    val showKeyringSheet: Boolean = false,
    val keyringSheetMode: KeyringSheetMode = KeyringSheetMode.UNLOCK,
    // Appearance
    val themeMode: ThemeMode = ThemeMode.DARK,
    // App Updates (Native GitHub Releases APK)
    val currentVersionName: String = "",
    val currentVersionCode: Int = 0,
    val latestRelease: ApkReleaseInfo? = null,
    val updateChecking: Boolean = false,
    val updateError: String? = null,
    val apkUpdateState: ApkUpdateState = ApkUpdateState.Idle,
    // Diagnostics
    val fcmDiagnostics: FcmDiagnostics = FcmDiagnostics(),
    val fcmServerRegistered: Boolean? = null,
    val fcmChecking: Boolean = false,
    val crashReports: List<CrashReportEntry> = emptyList(),
    val showCrashViewer: Boolean = false,
    // SMS Sync (privacy-first financial SMS + temporary live OTP)
    val smsSyncEnabled: Boolean = false,
    val smsPermissionsGranted: Boolean = false,
    val smsPermissionDenied: Boolean = false,
    val smsTempOtpUntilMs: Long = 0L,
    val smsTempOtpRemainingMs: Long = 0L,
    val smsLastSyncMs: Long = 0L,
    val smsLastSyncedCount: Int = 0,
    val smsServerTotalCount: Int? = null,
    val smsSyncing: Boolean = false,
    val smsSyncNotice: String? = null,
    val smsSyncError: String? = null,
    val isRefreshing: Boolean = false,
) {
    val smsTempOtpActive: Boolean
        get() = smsSyncEnabled && smsTempOtpRemainingMs > 0L

    val hasNewerApk: Boolean
        get() = latestRelease != null && latestRelease.versionCode > currentVersionCode

    val connectionDirty: Boolean
        get() = serverUrlInput.trim().trimEnd('/') != savedServerUrl ||
            apiUrlInput.trim().trimEnd('/') != savedApiUrl ||
            apiTokenInput.trim() != savedApiToken ||
            cfAccessClientIdInput.trim() != savedCfAccessClientId ||
            cfAccessClientSecretInput.trim() != savedCfAccessClientSecret

    val publicApiConfigured: Boolean
        get() = savedApiUrl.isNotBlank() && savedApiToken.isNotBlank()
}

enum class KeyringSheetMode {
    UNLOCK,
    SAVE_PASSWORD,
}

class SettingsViewModel(
    private val api: PcApiClient,
    private val prefs: AppPrefs,
    private val platform: SettingsPlatformBridge,
    autoLoad: Boolean = true,
    private val cache: LocalCache? = null,
) : ViewModel() {

    private data class HydratedPlatformState(
        val keyringVaultSupported: Boolean,
        val keyringHasSaved: Boolean,
        val currentVersionName: String,
        val currentVersionCode: Int,
        val fcmDiagnostics: FcmDiagnostics,
        val crashReports: List<CrashReportEntry>,
        val cachedCatCam: CatCamState?,
        val smsPermissionsGranted: Boolean,
    )

    private val _uiState = MutableStateFlow(
        SettingsUiState(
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
            themeMode = ThemeMode.fromId(prefs.current.value.themeMode.storageValue),
            apkUpdateState = platform.apkUpdateState.value,
            smsSyncEnabled = prefs.current.value.smsSyncEnabled,
            smsTempOtpUntilMs = prefs.current.value.smsTempOtpUntilMs,
            smsLastSyncMs = prefs.current.value.smsLastSyncMs,
            smsLastSyncedCount = prefs.current.value.smsLastSyncedCount,
        ),
    )
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    private var refreshJob: Job? = null
    private var pushDiagJob: Job? = null
    private var otpCountdownJob: Job? = null
    private var screenResumed = false
    private var smsSyncJob: Job? = null
    private var pushCheckInFlight: Boolean = false
    private var lastVerifiedPushToken: String? = null

    init {
        viewModelScope.launch {
            val hydrated = withContext(Dispatchers.IO) {
                HydratedPlatformState(
                    keyringVaultSupported = platform.keyringVaultSupported(),
                    keyringHasSaved = platform.keyringHasSaved(),
                    currentVersionName = platform.currentVersionName(),
                    currentVersionCode = platform.currentVersionCode(),
                    fcmDiagnostics = mergeFcmDiagnostics(platform.fcmDiagnostics(), prefs.current.value),
                    crashReports = platform.loadCrashReports(),
                    cachedCatCam = cache?.get<CatCamState>(CACHE_KEY_CATCAM),
                    smsPermissionsGranted = platform.hasSmsPermissions(),
                )
            }
            _uiState.update { cur ->
                cur.copy(
                    keyringVaultSupported = hydrated.keyringVaultSupported,
                    keyringHasSaved = hydrated.keyringHasSaved,
                    currentVersionName = hydrated.currentVersionName,
                    currentVersionCode = hydrated.currentVersionCode,
                    fcmDiagnostics = hydrated.fcmDiagnostics,
                    crashReports = hydrated.crashReports,
                    catCamState = cur.catCamState ?: hydrated.cachedCatCam,
                    smsPermissionsGranted = hydrated.smsPermissionsGranted,
                )
            }
        }
        viewModelScope.launch {
            var observedInitialPush = false
            var lastObservedPushToken: String? = null
            var lastObservedPushError: String? = null
            prefs.snapshots.collect { snap ->
                val pushChanged = observedInitialPush &&
                    (snap.pushToken != lastObservedPushToken || snap.pushError != lastObservedPushError)
                observedInitialPush = true
                lastObservedPushToken = snap.pushToken
                lastObservedPushError = snap.pushError

                val mergedFcm = withContext(Dispatchers.IO) {
                    mergeFcmDiagnostics(platform.fcmDiagnostics(), snap)
                }
                _uiState.update { cur ->
                    val shouldUpdateInputs = !cur.connectionDirty
                    cur.copy(
                        serverUrlInput = if (shouldUpdateInputs) snap.serverUrl else cur.serverUrlInput,
                        apiUrlInput = if (shouldUpdateInputs) snap.apiUrl else cur.apiUrlInput,
                        apiTokenInput = if (shouldUpdateInputs) snap.apiToken else cur.apiTokenInput,
                        cfAccessClientIdInput = if (shouldUpdateInputs) snap.cfAccessClientId else cur.cfAccessClientIdInput,
                        cfAccessClientSecretInput = if (shouldUpdateInputs) snap.cfAccessClientSecret else cur.cfAccessClientSecretInput,
                        savedServerUrl = snap.serverUrl,
                        savedApiUrl = snap.apiUrl,
                        savedApiToken = snap.apiToken,
                        savedCfAccessClientId = snap.cfAccessClientId,
                        savedCfAccessClientSecret = snap.cfAccessClientSecret,
                        themeMode = ThemeMode.fromId(snap.themeMode.storageValue),
                        fcmDiagnostics = mergedFcm,
                        smsSyncEnabled = snap.smsSyncEnabled,
                        smsTempOtpUntilMs = snap.smsTempOtpUntilMs,
                        smsLastSyncMs = snap.smsLastSyncMs,
                        smsLastSyncedCount = snap.smsLastSyncedCount,
                    )
                }
                syncOtpCountdown(snap.smsSyncEnabled, snap.smsTempOtpUntilMs)

                if (pushChanged && !pushCheckInFlight && !snap.isMemberSession) {
                    val token = mergedFcm.token
                    if (mergedFcm.notificationsEnabled &&
                        !token.isNullOrBlank() &&
                        (token != lastVerifiedPushToken || _uiState.value.fcmServerRegistered != true)
                    ) {
                        pushDiagJob?.cancel()
                        pushDiagJob = viewModelScope.launch {
                            loadPushDiagnostics(allowAutoRegister = false)
                        }
                    } else if (token.isNullOrBlank()) {
                        lastVerifiedPushToken = null
                        _uiState.update { it.copy(fcmServerRegistered = null) }
                    }
                }
            }
        }
        viewModelScope.launch {
            platform.apkUpdateState.collect { updateState ->
                _uiState.update { it.copy(apkUpdateState = updateState) }
            }
        }
        viewModelScope.launch {
            api.activeTransport.collect { transport ->
                _uiState.update { it.copy(activeTransport = transport) }
            }
        }
        if (autoLoad) {
            refreshInternal(showPullIndicator = false)
        }
    }

    fun onScreenPause() {
        screenResumed = false
        otpCountdownJob?.cancel()
    }

    fun onScreenResume() {
        screenResumed = true
        val current = prefs.current.value
        syncOtpCountdown(current.smsSyncEnabled, current.smsTempOtpUntilMs)
        val granted = platform.hasSmsPermissions()
        _uiState.update { cur ->
            cur.copy(
                smsPermissionsGranted = granted,
                smsPermissionDenied = if (granted) false else cur.smsPermissionDenied,
            )
        }
        if (refreshJob?.isActive == true) return
        refreshInternal(showPullIndicator = false)
    }

    fun refreshAll() {
        refreshJob?.cancel()
        refreshInternal(showPullIndicator = true)
    }

    private fun refreshInternal(showPullIndicator: Boolean) {
        refreshJob = viewModelScope.launch {
            if (showPullIndicator) {
                _uiState.update { it.copy(isRefreshing = true) }
            }
            try {
                val isMember = prefs.awaitLoaded().isMemberSession
                if (isMember) {
                    coroutineScope {
                        launch { testConnectionSuspend() }
                        launch { checkForApkUpdateSuspend() }
                    }
                } else {
                    coroutineScope {
                        launch { testConnectionSuspend() }
                        launch { loadAgentSummary() }
                        launch { loadVpn() }
                        launch { loadKbdLock() }
                        launch { loadCatCam() }
                        launch { loadKeyring() }
                        launch { loadSmsStatus() }
                        launch { loadPushDiagnostics(allowAutoRegister = true) }
                        launch { checkForApkUpdateSuspend() }
                    }
                }
            } finally {
                val isMember = prefs.current.value.isMemberSession
                if (isMember) {
                    _uiState.update { it.copy(isRefreshing = false) }
                } else {
                    val (crashes, hasSaved) = withContext(Dispatchers.IO) {
                        platform.loadCrashReports() to platform.keyringHasSaved()
                    }
                    _uiState.update {
                        it.copy(
                            crashReports = crashes,
                            keyringHasSaved = hasSaved,
                            isRefreshing = false,
                        )
                    }
                }
            }
        }
    }

    // ---- Connection & Public API ----

    fun onServerUrlChange(v: String) {
        _uiState.update { it.copy(serverUrlInput = v) }
    }

    fun onApiUrlChange(v: String) {
        _uiState.update { it.copy(apiUrlInput = v) }
    }

    fun onApiTokenChange(v: String) {
        _uiState.update { it.copy(apiTokenInput = v) }
    }

    fun onCfAccessClientIdChange(v: String) {
        _uiState.update { it.copy(cfAccessClientIdInput = v) }
    }

    fun onCfAccessClientSecretChange(v: String) {
        _uiState.update { it.copy(cfAccessClientSecretInput = v) }
    }

    fun saveConnection() {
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
            testConnectionSuspend()
            platform.registerFcmToken()
            loadPushDiagnostics(allowAutoRegister = false)
        }
    }

    /**
     * Fetches `GET /pc/api/public-config` directly over Tailscale `serverUrl` and populates +
     * saves all 4 Public API fields in one tap.
     */
    fun syncPublicApiFromTailscale() {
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
            when (val res = api.getJson<PublicConfigResponse>(
                pathOrUrl = "/pc/api/public-config",
                timeoutMs = 8_000L,
                forceTailscale = true,
            )) {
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
                                publicApiError = "Laptop has no ~/.config/pc-control/api-token configured yet.",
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
                            publicApiNotice = if (syncedCfId.isNotEmpty() && syncedCfSecret.isNotEmpty()) {
                                "Synced public API & Cloudflare Access tokens from Tailscale."
                            } else {
                                "Synced API token from Tailscale (CF Access token missing on laptop)."
                            },
                        )
                    }
                    testConnectionSuspend()
                }
                is ApiResult.Error -> {
                    val hint = if (res.statusCode == 0) {
                        "Connect Tailscale on this phone to sync credentials from the laptop."
                    } else {
                        res.message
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

    /**
     * Verifies `GET /pc/api/info` directly against the entered `apiUrl` with both tokens and
     * displays measured latency and host result.
     */
    fun testPublicApi() {
        if (_uiState.value.publicApiTesting) return
        val cur = _uiState.value
        val cleanUrl = AppPrefs.normalizeApiUrl(cur.apiUrlInput)
        val cleanToken = cur.apiTokenInput.trim()
        val cleanCfId = cur.cfAccessClientIdInput.trim()
        val cleanCfSecret = cur.cfAccessClientSecretInput.trim()

        if (!cleanUrl.startsWith("https://") && !cleanUrl.startsWith("http://")) {
            _uiState.update { it.copy(publicApiError = "API URL must start with https:// or http://", publicApiNotice = null) }
            return
        }
        if (cleanToken.isEmpty()) {
            _uiState.update { it.copy(publicApiError = "Enter an API Bearer token or sync from Tailscale first.", publicApiNotice = null) }
            return
        }

        _uiState.update { it.copy(publicApiTesting = true, publicApiError = null, publicApiNotice = null) }
        viewModelScope.launch {
            val (rawRes, latencyMs) = api.testDirectPublicApi(
                apiUrl = cleanUrl,
                apiToken = cleanToken,
                cfAccessClientId = cleanCfId,
                cfAccessClientSecret = cleanCfSecret,
                timeoutMs = 10_000L,
            )
            when (rawRes) {
                is ApiResult.Success -> {
                    val parsedHost = runCatching {
                        api.json.decodeFromString(ServerInfo.serializer(), rawRes.data).host
                    }.getOrNull()?.let { formatShortHostname(it) }?.takeIf { it.isNotBlank() }
                    val summary = if (parsedHost != null) {
                        "Public API OK · $parsedHost · ${latencyMs} ms"
                    } else {
                        "Public API OK · ${latencyMs} ms"
                    }
                    _uiState.update {
                        it.copy(
                            publicApiTesting = false,
                            publicApiNotice = summary,
                            publicApiError = null,
                        )
                    }
                }
                is ApiResult.Error -> {
                    _uiState.update {
                        it.copy(
                            publicApiTesting = false,
                            publicApiError = "Public API check failed (${latencyMs} ms): ${rawRes.message}",
                            publicApiNotice = null,
                        )
                    }
                }
            }
        }
    }

    fun testConnection() {
        viewModelScope.launch {
            testConnectionSuspend()
        }
    }

    private suspend fun testConnectionSuspend() {
        _uiState.update { it.copy(connectionTesting = true, connectionError = null) }
        val infoRes = api.getJson<ServerInfo>("/pc/api/info")
        val whoRes = api.getJson<WhoAmIResponse>("/pc/api/whoami")
        when (infoRes) {
            is ApiResult.Success -> {
                val who = (whoRes as? ApiResult.Success)?.data
                _uiState.update {
                    it.copy(
                        serverInfo = infoRes.data,
                        whoAmI = who?.login,
                        whoAmIAuth = who?.auth,
                        connectionTesting = false,
                        connectionError = null,
                    )
                }
            }
            is ApiResult.Error -> {
                _uiState.update {
                    it.copy(
                        connectionTesting = false,
                        connectionError = infoRes.message,
                    )
                }
            }
        }
    }

    // ---- Agent Summary ----

    private suspend fun loadAgentSummary() {
        when (val res = api.getJson<AgentSummaryState>("/pc/api/agent")) {
            is ApiResult.Success -> _uiState.update { it.copy(agentSummary = res.data) }
            is ApiResult.Error -> Unit
        }
    }

    // ---- VPN ----

    private suspend fun loadVpn() {
        when (val res = api.getJson<VpnState>("/pc/api/vpn")) {
            is ApiResult.Success -> _uiState.update { it.copy(vpnState = res.data, vpnError = null) }
            is ApiResult.Error -> _uiState.update { it.copy(vpnError = res.message) }
        }
    }

    fun toggleVpn(enabled: Boolean) {
        if (_uiState.value.vpnBusy) return
        val previous = _uiState.value.vpnState
        _uiState.update { it.copy(vpnPending = enabled, vpnBusy = true, vpnError = null) }
        viewModelScope.launch {
            when (val res = api.postJson<VpnToggleRequest, VpnState>("/pc/api/vpn", VpnToggleRequest(enabled))) {
                is ApiResult.Success -> {
                    _uiState.update {
                        it.copy(vpnState = res.data, vpnPending = null, vpnBusy = false, vpnError = null)
                    }
                }
                is ApiResult.Error -> {
                    _uiState.update {
                        it.copy(vpnState = previous, vpnPending = null, vpnBusy = false, vpnError = res.message)
                    }
                }
            }
        }
    }

    // ---- Keyboard Lock ----

    private suspend fun loadKbdLock() {
        when (val res = api.getJson<KbdLockState>("/pc/api/kbd-lock")) {
            is ApiResult.Success -> _uiState.update { it.copy(kbdLockState = res.data, kbdLockError = null) }
            is ApiResult.Error -> _uiState.update { it.copy(kbdLockError = res.message) }
        }
    }

    fun toggleKbdLock(enabled: Boolean) {
        if (_uiState.value.kbdLockBusy) return
        val previous = _uiState.value.kbdLockState
        _uiState.update { it.copy(kbdLockPending = enabled, kbdLockBusy = true, kbdLockError = null) }
        viewModelScope.launch {
            when (val res = api.postJson<KbdLockToggleRequest, KbdLockState>("/pc/api/kbd-lock", KbdLockToggleRequest(enabled))) {
                is ApiResult.Success -> {
                    _uiState.update {
                        it.copy(kbdLockState = res.data, kbdLockPending = null, kbdLockBusy = false, kbdLockError = null)
                    }
                }
                is ApiResult.Error -> {
                    _uiState.update {
                        it.copy(kbdLockState = previous, kbdLockPending = null, kbdLockBusy = false, kbdLockError = res.message)
                    }
                }
            }
        }
    }

    // ---- Cat Cams ----

    private suspend fun loadCatCam() {
        when (val res = api.getJson<CatCamState>("/pc/api/catcam")) {
            is ApiResult.Success -> {
                cache?.putAsync(CACHE_KEY_CATCAM, res.data)
                _uiState.update { it.copy(catCamState = res.data, catCamError = null) }
            }
            is ApiResult.Error -> _uiState.update { it.copy(catCamError = res.message) }
        }
    }

    fun toggleCatCam(enabled: Boolean) {
        if (_uiState.value.catCamBusy) return
        val previous = _uiState.value.catCamState
        _uiState.update { it.copy(catCamPending = enabled, catCamBusy = true, catCamError = null) }
        viewModelScope.launch {
            when (
                val res = api.postJson<CatCamToggleRequest, CatCamState>(
                    pathOrUrl = "/pc/api/catcam",
                    body = CatCamToggleRequest(enabled = enabled),
                    timeoutMs = 30_000L,
                )
            ) {
                is ApiResult.Success -> {
                    cache?.putAsync(CACHE_KEY_CATCAM, res.data)
                    _uiState.update {
                        it.copy(catCamState = res.data, catCamPending = null, catCamBusy = false, catCamError = null)
                    }
                }
                is ApiResult.Error -> {
                    _uiState.update {
                        it.copy(catCamState = previous, catCamPending = null, catCamBusy = false, catCamError = res.message)
                    }
                }
            }
        }
    }

    // ---- Keyring ----

    private suspend fun loadKeyring() {
        val hasSaved = platform.keyringHasSaved()
        when (val res = api.getJson<KeyringStatus>("/pc/api/keyring")) {
            is ApiResult.Success -> _uiState.update {
                it.copy(keyringStatus = res.data, keyringHasSaved = hasSaved)
            }
            is ApiResult.Error -> _uiState.update { it.copy(keyringHasSaved = hasSaved) }
        }
    }

    fun openKeyringUnlockSheet() {
        _uiState.update {
            it.copy(
                showKeyringSheet = true,
                keyringSheetMode = KeyringSheetMode.UNLOCK,
                keyringError = null,
                keyringNotice = null,
            )
        }
    }

    fun openKeyringSaveSheet() {
        _uiState.update {
            it.copy(
                showKeyringSheet = true,
                keyringSheetMode = KeyringSheetMode.SAVE_PASSWORD,
                keyringError = null,
                keyringNotice = null,
            )
        }
    }

    fun closeKeyringSheet() {
        if (_uiState.value.keyringBusy) return
        _uiState.update { it.copy(showKeyringSheet = false) }
    }

    fun clearKeyringFeedback() {
        _uiState.update { it.copy(keyringError = null, keyringNotice = null) }
    }

    fun unlockKeyringWithBiometricsOrPrompt() {
        if (_uiState.value.keyringBusy) return
        if (!platform.keyringHasSaved()) {
            openKeyringUnlockSheet()
            return
        }
        _uiState.update { it.copy(keyringBusy = true, keyringError = null, keyringNotice = null) }
        viewModelScope.launch {
            when (val vault = platform.keyringDecrypt()) {
                is VaultResult.Cancelled -> {
                    _uiState.update { it.copy(keyringBusy = false, keyringHasSaved = platform.keyringHasSaved()) }
                }
                is VaultResult.Error -> {
                    _uiState.update {
                        it.copy(
                            keyringBusy = false,
                            keyringHasSaved = platform.keyringHasSaved(),
                            keyringError = vault.message,
                            showKeyringSheet = vault.invalidated,
                            keyringSheetMode = KeyringSheetMode.UNLOCK,
                        )
                    }
                }
                is VaultResult.Success -> {
                    submitUnlockPassword(vault.plaintext, saveAfter = false)
                }
            }
        }
    }

    fun submitKeyringManualUnlock(password: String, saveOnPhone: Boolean) {
        if (_uiState.value.keyringBusy) return
        if (password.isEmpty()) {
            _uiState.update { it.copy(keyringError = "Enter your keyring password.") }
            return
        }
        _uiState.update { it.copy(keyringBusy = true, keyringError = null, keyringNotice = null) }
        viewModelScope.launch {
            submitUnlockPassword(password, saveAfter = saveOnPhone)
        }
    }

    fun saveKeyringPassword(password: String) {
        if (_uiState.value.keyringBusy) return
        if (password.isEmpty()) {
            _uiState.update { it.copy(keyringError = "Enter your keyring password.") }
            return
        }
        _uiState.update { it.copy(keyringBusy = true, keyringError = null, keyringNotice = null) }
        viewModelScope.launch {
            when (val res = platform.keyringSave(password)) {
                is VaultResult.Success -> {
                    _uiState.update {
                        it.copy(
                            keyringBusy = false,
                            keyringHasSaved = platform.keyringHasSaved(),
                            keyringNotice = "Keyring password saved on this phone.",
                            keyringError = null,
                            showKeyringSheet = false,
                        )
                    }
                }
                is VaultResult.Cancelled -> {
                    _uiState.update { it.copy(keyringBusy = false) }
                }
                is VaultResult.Error -> {
                    _uiState.update { it.copy(keyringBusy = false, keyringError = res.message) }
                }
            }
        }
    }

    fun forgetKeyringPassword() {
        platform.keyringForget()
        _uiState.update {
            it.copy(
                keyringHasSaved = platform.keyringHasSaved(),
                keyringError = null,
                keyringNotice = "Saved keyring password removed.",
            )
        }
    }

    private suspend fun submitUnlockPassword(password: String, saveAfter: Boolean) {
        when (val res = api.postJson<KeyringUnlockRequest, KeyringUnlockResponse>(
            "/pc/api/keyring/unlock",
            KeyringUnlockRequest(password),
        )) {
            is ApiResult.Success -> {
                val status = KeyringStatus(locked = res.data.locked, rdp = res.data.rdp)
                var notice = if (status.locked) "Keyring is still locked." else "Keyring unlocked · RDP ${status.rdp}"
                if (saveAfter && !status.locked && platform.keyringVaultSupported()) {
                    when (val saved = platform.keyringSave(password)) {
                        is VaultResult.Success -> notice = "$notice · saved on phone"
                        is VaultResult.Error -> notice = "$notice (not saved: ${saved.message})"
                        is VaultResult.Cancelled -> Unit
                    }
                }
                _uiState.update {
                    it.copy(
                        keyringStatus = status,
                        keyringHasSaved = platform.keyringHasSaved(),
                        keyringBusy = false,
                        keyringError = null,
                        keyringNotice = notice,
                        showKeyringSheet = false,
                    )
                }
            }
            is ApiResult.Error -> {
                val msg = when (res.statusCode) {
                    401 -> "Wrong keyring password."
                    429 -> res.message.ifBlank { "Too many failed unlock attempts. Try again later." }
                    else -> res.message
                }
                _uiState.update { it.copy(keyringBusy = false, keyringError = msg) }
            }
        }
    }

    // ---- Appearance ----

    fun setThemeMode(mode: ThemeMode) {
        _uiState.update { it.copy(themeMode = mode) }
        viewModelScope.launch {
            prefs.setThemeMode(com.neekhar.pccontrol.core.theme.ThemeMode.fromStorage(mode.id))
        }
    }

    // ---- App Updates (Native GitHub Releases APK) ----

    fun checkForApkUpdate() {
        viewModelScope.launch {
            checkForApkUpdateSuspend()
        }
    }

    private suspend fun checkForApkUpdateSuspend() {
        _uiState.update { it.copy(updateChecking = true, updateError = null) }
        try {
            val primary = api.getJson<ApkReleaseInfo>(GITHUB_VERSION_URL, timeoutMs = 15_000L)
            val result = (primary as? ApiResult.Success)?.data
                ?: (api.getJson<ApkReleaseInfo>("/pc/api/ota/apk/version.json", timeoutMs = 15_000L) as? ApiResult.Success)?.data
            if (result != null) {
                _uiState.update {
                    it.copy(latestRelease = result, updateChecking = false, updateError = null)
                }
            } else {
                _uiState.update {
                    it.copy(updateChecking = false, updateError = "Could not check GitHub Releases for updates.")
                }
            }
        } finally {
            _uiState.update { it.copy(updateChecking = false) }
        }
    }

    fun installLatestApk() {
        val url = _uiState.value.latestRelease?.downloadUrl?.takeIf { it.isNotBlank() } ?: GITHUB_APK_URL
        platform.downloadAndInstallApk(url)
    }

    // ---- Diagnostics ----

    private fun mergeFcmDiagnostics(platformDiag: FcmDiagnostics, snap: AppPrefsSnapshot): FcmDiagnostics {
        val effectiveToken = platformDiag.token?.takeIf { it.isNotBlank() }
            ?: snap.pushToken?.takeIf { it.isNotBlank() }
        val effectiveError = if (effectiveToken != null) {
            null
        } else {
            platformDiag.error?.takeIf { it.isNotBlank() }
                ?: snap.pushError?.takeIf { it.isNotBlank() }
        }
        return platformDiag.copy(token = effectiveToken, error = effectiveError)
    }

    private suspend fun queryPushServerRegistered(token: String): Boolean? {
        val encoded = withContext(Dispatchers.IO) { URLEncoder.encode(token, "UTF-8") }
        return when (val res = api.getJson<PushStatusResponse>("/pc/api/push/status?token=$encoded")) {
            is ApiResult.Success -> res.data.registered
            is ApiResult.Error -> null
        }
    }

    private suspend fun loadPushDiagnostics(allowAutoRegister: Boolean = true) {
        pushCheckInFlight = true
        _uiState.update { it.copy(fcmChecking = true) }
        try {
            val snap = prefs.awaitLoaded()
            var diag = mergeFcmDiagnostics(platform.fcmDiagnostics(), snap)
            _uiState.update { it.copy(fcmDiagnostics = diag) }

            if (!diag.notificationsEnabled) {
                lastVerifiedPushToken = null
                _uiState.update { it.copy(fcmServerRegistered = null) }
                return
            }

            if (diag.token.isNullOrBlank()) {
                if (!allowAutoRegister) {
                    lastVerifiedPushToken = null
                    _uiState.update { it.copy(fcmServerRegistered = null) }
                    return
                }
                platform.registerFcmToken()
                diag = mergeFcmDiagnostics(platform.fcmDiagnostics(), prefs.current.value)
                _uiState.update { it.copy(fcmDiagnostics = diag) }
                val recoveredToken = diag.token
                if (recoveredToken.isNullOrBlank()) {
                    lastVerifiedPushToken = null
                    _uiState.update { it.copy(fcmServerRegistered = null) }
                    return
                }
                val registered = queryPushServerRegistered(recoveredToken)
                lastVerifiedPushToken = if (registered == true) recoveredToken else null
                _uiState.update { it.copy(fcmServerRegistered = registered) }
                return
            }

            val token = diag.token ?: return
            var registered = queryPushServerRegistered(token)
            if (registered == false && allowAutoRegister) {
                platform.registerFcmToken()
                diag = mergeFcmDiagnostics(platform.fcmDiagnostics(), prefs.current.value)
                _uiState.update { it.copy(fcmDiagnostics = diag) }
                val refreshedToken = diag.token
                registered = if (!refreshedToken.isNullOrBlank()) {
                    queryPushServerRegistered(refreshedToken)
                } else {
                    false
                }
            }

            lastVerifiedPushToken = if (registered == true) diag.token else null
            _uiState.update { it.copy(fcmServerRegistered = registered) }
        } finally {
            pushCheckInFlight = false
            _uiState.update { it.copy(fcmChecking = false) }
        }
    }

    fun retryPushRegistration() {
        pushDiagJob?.cancel()
        pushDiagJob = viewModelScope.launch {
            _uiState.update { it.copy(fcmChecking = true) }
            try {
                platform.registerFcmToken()
                loadPushDiagnostics(allowAutoRegister = false)
            } finally {
                _uiState.update { it.copy(fcmChecking = false) }
            }
        }
    }

    fun openNotificationSettings() {
        platform.openNotificationSettings()
    }

    fun setCrashViewerVisible(visible: Boolean) {
        _uiState.update {
            it.copy(
                showCrashViewer = visible,
                crashReports = if (visible) platform.loadCrashReports() else it.crashReports,
            )
        }
    }

    fun clearCrashReports() {
        platform.clearCrashReports()
        _uiState.update { it.copy(crashReports = emptyList()) }
    }

    // ---- SMS Sync (Privacy-first financial SMS + Temp OTP) ----

    private suspend fun loadSmsStatus() {
        val granted = withContext(Dispatchers.IO) { platform.hasSmsPermissions() }
        _uiState.update { cur ->
            cur.copy(
                smsPermissionsGranted = granted,
                smsPermissionDenied = if (granted) false else cur.smsPermissionDenied,
            )
        }
        when (val res = api.getJson<SmsServerStatus>("/pc/api/sms/status")) {
            is ApiResult.Success -> _uiState.update { it.copy(smsServerTotalCount = res.data.totalCount) }
            is ApiResult.Error -> Unit
        }
    }

    private fun syncOtpCountdown(syncEnabled: Boolean, untilMs: Long) {
        otpCountdownJob?.cancel()
        if (!syncEnabled || untilMs <= 0L) {
            _uiState.update { it.copy(smsTempOtpRemainingMs = 0L) }
            return
        }
        val initialRem = (untilMs - System.currentTimeMillis()).coerceAtLeast(0L)
        if (initialRem <= 0L) {
            _uiState.update { it.copy(smsTempOtpUntilMs = 0L, smsTempOtpRemainingMs = 0L) }
            viewModelScope.launch { prefs.setSmsTempOtpUntilMs(0L) }
            return
        }
        _uiState.update { it.copy(smsTempOtpRemainingMs = initialRem) }
        if (!screenResumed) return
        otpCountdownJob = viewModelScope.launch {
            while (true) {
                val rem = (untilMs - System.currentTimeMillis()).coerceAtLeast(0L)
                _uiState.update { it.copy(smsTempOtpRemainingMs = rem) }
                if (rem <= 0L) {
                    prefs.setSmsTempOtpUntilMs(0L)
                    break
                }
                delay(1_000L)
            }
        }
    }

    fun onSmsPermissionsGranted(enableAndSync: Boolean = true) {
        _uiState.update {
            it.copy(
                smsPermissionsGranted = true,
                smsPermissionDenied = false,
                smsSyncError = null,
            )
        }
        if (enableAndSync) {
            setSmsSyncEnabled(true)
        }
    }

    fun onSmsPermissionsDenied() {
        _uiState.update {
            it.copy(
                smsPermissionsGranted = platform.hasSmsPermissions(),
                smsPermissionDenied = true,
                smsSyncEnabled = false,
                smsSyncError = null,
            )
        }
        viewModelScope.launch {
            prefs.setSmsSyncEnabled(false)
        }
    }

    fun setSmsSyncEnabled(enabled: Boolean) {
        if (enabled && !platform.hasSmsPermissions()) {
            onSmsPermissionsDenied()
            return
        }
        _uiState.update {
            it.copy(
                smsSyncEnabled = enabled,
                smsPermissionDenied = false,
                smsSyncError = null,
                smsSyncNotice = null,
                smsTempOtpUntilMs = if (enabled) it.smsTempOtpUntilMs else 0L,
                smsTempOtpRemainingMs = if (enabled) it.smsTempOtpRemainingMs else 0L,
            )
        }
        if (!enabled) {
            otpCountdownJob?.cancel()
        }
        viewModelScope.launch {
            prefs.setSmsSyncEnabled(enabled)
            if (enabled) {
                syncSmsNowInternal()
            }
        }
    }

    fun toggleTempOtpAccess(enabled: Boolean) {
        val cur = _uiState.value
        if (enabled && (!cur.smsSyncEnabled || !cur.smsPermissionsGranted)) return
        val untilMs = if (enabled) System.currentTimeMillis() + SmsFilter.TEMP_OTP_DURATION_MS else 0L
        _uiState.update {
            it.copy(
                smsTempOtpUntilMs = untilMs,
                smsTempOtpRemainingMs = if (enabled) SmsFilter.TEMP_OTP_DURATION_MS else 0L,
            )
        }
        syncOtpCountdown(cur.smsSyncEnabled, untilMs)
        viewModelScope.launch {
            prefs.setSmsTempOtpUntilMs(untilMs)
        }
    }

    fun syncSmsNow() {
        if (_uiState.value.smsSyncing) return
        if (!platform.hasSmsPermissions()) {
            onSmsPermissionsDenied()
            return
        }
        smsSyncJob?.cancel()
        smsSyncJob = viewModelScope.launch {
            syncSmsNowInternal()
        }
    }

    private suspend fun syncSmsNowInternal() {
        if (_uiState.value.smsSyncing) return
        _uiState.update { it.copy(smsSyncing = true, smsSyncError = null, smsSyncNotice = null) }
        val result = platform.backfillFinancialSms(days = 30)
        result.fold(
            onSuccess = { res ->
                val notice = when {
                    res.inserted > 0 -> "Synced ${res.inserted} new financial SMS."
                    res.matched > 0 -> "Up to date · ${res.matched} financial SMS checked."
                    else -> "No financial SMS found in the last 30 days."
                }
                _uiState.update {
                    it.copy(
                        smsSyncing = false,
                        smsLastSyncMs = res.syncedAtMs,
                        smsLastSyncedCount = res.matched,
                        smsSyncNotice = notice,
                        smsSyncError = null,
                    )
                }
                loadSmsStatus()
            },
            onFailure = { err ->
                _uiState.update {
                    it.copy(
                        smsSyncing = false,
                        smsSyncError = err.message ?: "SMS sync failed.",
                        smsSyncNotice = null,
                    )
                }
            },
        )
    }

    fun openAppDetailsSettings() {
        platform.openAppDetailsSettings()
    }

    companion object {
        private const val CACHE_KEY_CATCAM = "catcam:state"
        const val GITHUB_VERSION_URL = "https://github.com/ayushneekhar/pc-control/releases/latest/download/version.json"
        const val GITHUB_APK_URL = "https://github.com/ayushneekhar/pc-control/releases/latest/download/pc-control.apk"
    }
}
