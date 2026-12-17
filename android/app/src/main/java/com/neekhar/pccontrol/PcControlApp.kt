package com.neekhar.pccontrol

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.fragment.app.FragmentActivity
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.intercept.Interceptor
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.ImageResult
import coil3.request.crossfade
import com.neekhar.pccontrol.core.network.ApiTransportManager
import com.neekhar.pccontrol.core.network.PcApiClient
import okhttp3.OkHttpClient
import com.neekhar.pccontrol.core.platform.ApkInstallCoordinator
import com.neekhar.pccontrol.core.platform.ApkRelease
import com.neekhar.pccontrol.core.platform.ApkUpdateState
import com.neekhar.pccontrol.core.platform.ApkUpdater
import com.neekhar.pccontrol.core.platform.BiometricSigner
import com.neekhar.pccontrol.core.platform.BiometricStatus
import com.neekhar.pccontrol.core.platform.CrashReporter
import com.neekhar.pccontrol.core.platform.InstallActionResult
import com.neekhar.pccontrol.core.platform.InstallLaunchResult
import com.neekhar.pccontrol.core.platform.KeyringSaveResult
import com.neekhar.pccontrol.core.platform.KeyringVault
import com.neekhar.pccontrol.core.platform.LiveDownloadsController
import com.neekhar.pccontrol.core.platform.PcNotifier
import com.neekhar.pccontrol.core.platform.PlatformException
import com.neekhar.pccontrol.core.platform.PlatformPrefs
import com.neekhar.pccontrol.core.platform.PushManager
import com.neekhar.pccontrol.core.platform.PushRegisterResult
import com.neekhar.pccontrol.core.platform.RootApprovalRequest
import com.neekhar.pccontrol.core.platform.RootDecision
import com.neekhar.pccontrol.core.platform.RootSignOutcome
import com.neekhar.pccontrol.core.storage.AppPrefs
import com.neekhar.pccontrol.core.storage.LocalCache
import com.neekhar.pccontrol.feature.auth.AuthSessionManager
import com.neekhar.pccontrol.feature.cams.CamsRepository
import com.neekhar.pccontrol.feature.cams.WebRtcRuntime
import com.neekhar.pccontrol.feature.chat.BrowserHandoffRepository
import com.neekhar.pccontrol.feature.chat.ChatRepository
import com.neekhar.pccontrol.feature.jobs.JobsRepository
import com.neekhar.pccontrol.feature.root.Decision
import com.neekhar.pccontrol.feature.root.RootRequest
import com.neekhar.pccontrol.feature.root.EnrollmentKey
import com.neekhar.pccontrol.feature.root.RootSignerBridge
import com.neekhar.pccontrol.feature.root.SignOutcome
import com.neekhar.pccontrol.feature.seerr.SeerrRepository
import com.neekhar.pccontrol.feature.settings.CrashReportEntry
import com.neekhar.pccontrol.feature.settings.FcmDiagnostics
import com.neekhar.pccontrol.feature.settings.SettingsPlatformBridge
import com.neekhar.pccontrol.feature.settings.VaultResult
import com.neekhar.pccontrol.feature.space.SpaceRepository
import com.neekhar.pccontrol.feature.tvremote.TvRemoteRepository
import com.neekhar.pccontrol.feature.watch.WatchHostApplication
import com.neekhar.pccontrol.feature.watch.WatchNotificationDestination
import com.neekhar.pccontrol.feature.watch.downloads.WatchDownloadManager
import com.neekhar.pccontrol.feature.watch.player.WatchPlayerRepository
import com.neekhar.pccontrol.feature.watch.voice.VoiceChatManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Application-scoped dependency container providing core storage, networking,
 * native platform services, and feature repositories.
 */
class AppContainer(
    private val appContext: Context,
    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    val prefs: AppPrefs = AppPrefs(appContext)
    private val sharedOkHttpClient: OkHttpClient = PcApiClient.createDefaultOkHttpClient(
        prefs = prefs,
        cacheDir = appContext.cacheDir,
    )
    val transportManager: ApiTransportManager = ApiTransportManager(
        prefs = prefs,
        probeClient = sharedOkHttpClient.newBuilder()
            .retryOnConnectionFailure(false)
            .build(),
        context = appContext,
        scope = appScope,
    )
    val apiClient: PcApiClient = PcApiClient(
        prefs = prefs,
        okHttpClient = sharedOkHttpClient,
        transportManager = transportManager,
    )
    val cache: LocalCache = LocalCache(appContext, apiClient.json)
    val authSessionManager: AuthSessionManager = AuthSessionManager(
        api = apiClient,
        prefs = prefs,
        cache = cache,
        appScope = appScope,
    )

    // Platform services
    val biometricSigner: BiometricSigner = BiometricSigner
    val keyringVault: KeyringVault = KeyringVault
    val pushManager: PushManager = PushManager
    val notifier: PcNotifier = PcNotifier
    val crashReporter: CrashReporter = CrashReporter
    val apkUpdater: ApkUpdater = ApkUpdater(context = appContext)

    private val apkInstallCoordinator: ApkInstallCoordinator = ApkInstallCoordinator(
        currentState = { apkUpdater.state.value },
        setError = { msg ->
            Log.w("PcControlApp", "APK update error: $msg")
            apkUpdater.reportError(msg)
        },
        resolveRelease = { apkUrl ->
            val existingRelease = when (val st = apkUpdater.state.value) {
                is ApkUpdateState.UpdateAvailable -> st.release
                is ApkUpdateState.ReadyToInstall -> st.release
                else -> null
            }
            val serverUrl = prefs.awaitLoaded().serverUrl
            val release = existingRelease ?: apkUpdater.checkForUpdate(serverUrl)
                .getOrNull()?.release
                ?: ApkRelease(
                    versionName = "latest",
                    versionCode = apkUpdater.installedVersion().second.toInt() + 1,
                    sha256 = "",
                    size = 0L,
                    downloadUrl = apkUrl,
                )
            val targetUrl = release.downloadUrl?.takeIf { it.isNotBlank() } ?: apkUrl
            release to targetUrl
        },
        download = { release, targetUrl ->
            apkUpdater.downloadUpdate(release, targetUrl)
        },
        launchInstall = { apkFile ->
            withContext(Dispatchers.Main) {
                when (val launch = apkUpdater.launchInstall(apkFile)) {
                    is InstallLaunchResult.Launched -> InstallActionResult.Launched
                    is InstallLaunchResult.PermissionRequired -> InstallActionResult.PermissionRequired {
                        withContext(Dispatchers.Main) {
                            appContext.startActivity(launch.settingsIntent)
                        }
                    }
                    is InstallLaunchResult.Failed -> InstallActionResult.Failed(launch.message)
                }
            }
        },
    )

    // Feature repositories
    val chatRepository: ChatRepository = ChatRepository(apiClient, cache)
    val browserHandoffRepository: BrowserHandoffRepository = BrowserHandoffRepository(apiClient)
    val jobsRepository: JobsRepository = JobsRepository(apiClient, appContext.cacheDir)
    val camsRepository: CamsRepository = CamsRepository(apiClient, cache)
    val seerrRepository: SeerrRepository = SeerrRepository(apiClient, cache)
    val spaceRepository: SpaceRepository = SpaceRepository(apiClient, cache)
    val tvRemoteRepository: TvRemoteRepository = TvRemoteRepository(apiClient)
    val watchPlayerRepository: WatchPlayerRepository = WatchPlayerRepository(apiClient)
    val watchDownloadManager: WatchDownloadManager by lazy {
        WatchDownloadManager(
            context = appContext,
            api = apiClient,
            transportManager = transportManager,
            prefs = prefs,
        )
    }
    private val voiceChatManagerLazy = lazy {
        VoiceChatManager(
            context = appContext,
            watchPlayerRepository = watchPlayerRepository,
            baseOkHttpClient = sharedOkHttpClient,
            prefs = prefs,
            appScope = appScope,
        )
    }
    val voiceChatManager: VoiceChatManager get() = voiceChatManagerLazy.value

    fun setVoiceForeground(foreground: Boolean) {
        if (voiceChatManagerLazy.isInitialized()) {
            voiceChatManagerLazy.value.setForeground(foreground)
        }
    }

    init {
        installPlatformPrefHooks()
        syncPrefsToPlatformStorage()
        authSessionManager.start()
        pushManager.onTokenRefreshed = { token ->
            appScope.launch(Dispatchers.IO) {
                runCatching { prefs.setPushStatus(token, null) }
            }
        }
    }

    private fun installPlatformPrefHooks() {
        PlatformPrefs.serverUrlProvider = { prefs.current.value.serverUrl }
        PlatformPrefs.apiTargetProvider = {
            apiClient.resolveApiTarget().let { it.baseUrl to it.headers }
        }
        PlatformPrefs.apiUrlProvider = { prefs.current.value.apiUrl }
        PlatformPrefs.apiTokenProvider = { prefs.current.value.activeBearerToken }
        PlatformPrefs.cfAccessClientIdProvider = { prefs.current.value.cfAccessClientId }
        PlatformPrefs.cfAccessClientSecretProvider = { prefs.current.value.cfAccessClientSecret }
        PlatformPrefs.chatBaseUrlProvider = { apiClient.apiBaseUrl }
        PlatformPrefs.chatTokenProvider = {
            prefs.current.value.apiToken.ifBlank { prefs.current.value.chatToken }
        }
        PlatformPrefs.deviceFingerprintProvider = {
            prefs.current.value.deviceFingerprint ?: biometricSigner.info()?.fingerprint
        }
    }

    private fun syncPrefsToPlatformStorage() {
        appScope.launch(Dispatchers.IO) {
            var seededPushFromPlatform = false
            prefs.snapshots.collect { snap ->
                PlatformPrefs.setServerUrl(appContext, snap.serverUrl)
                PlatformPrefs.setPublicApiConfig(
                    ctx = appContext,
                    apiUrl = snap.apiUrl,
                    apiToken = snap.activeBearerToken,
                    cfAccessClientId = snap.cfAccessClientId,
                    cfAccessClientSecret = snap.cfAccessClientSecret,
                )
                PlatformPrefs.setChatConfig(appContext, snap.chatUrl, snap.chatToken)
                if (!snap.deviceFingerprint.isNullOrBlank()) {
                    PlatformPrefs.setDeviceFingerprint(appContext, snap.deviceFingerprint)
                }
                if (!seededPushFromPlatform) {
                    seededPushFromPlatform = true
                    if (snap.pushToken.isNullOrBlank()) {
                        val existingToken = PlatformPrefs.pushToken(appContext)?.takeIf { it.isNotBlank() }
                        val existingErr = PlatformPrefs.pushError(appContext)?.takeIf { it.isNotBlank() }
                        if (existingToken != null || existingErr != null) {
                            prefs.setPushStatus(existingToken, existingErr)
                        }
                    }
                }
            }
        }
    }

    private suspend fun syncPushResultToPrefs(result: PushRegisterResult) {
        when (result) {
            is PushRegisterResult.Success -> prefs.setPushStatus(result.token, null)
            is PushRegisterResult.Failure -> prefs.setPushStatus(PlatformPrefs.pushToken(appContext), result.error)
        }
    }

    fun startBackgroundTasks() {
        notifier.ensureChannels(appContext)
        appScope.launch(Dispatchers.IO) {
            runCatching {
                val snap = prefs.awaitLoaded()
                if (!snap.isMemberSession) {
                    crashReporter.uploadPending(appContext, apiClient.okHttpClient)
                }
            }
        }
        appScope.launch(Dispatchers.IO) {
            runCatching {
                val snap = prefs.awaitLoaded()
                if (!snap.isMemberSession && pushManager.isFirebaseAvailable(appContext)) {
                    val result = pushManager.register(appContext, apiClient.okHttpClient)
                    syncPushResultToPrefs(result)
                }
            }
        }
        appScope.launch(Dispatchers.IO) {
            runCatching {
                prefs.awaitLoaded()
                LiveDownloadsController.startIfDownloading(appContext, apiClient.okHttpClient)
            }
        }
        appScope.launch(Dispatchers.IO) {
            runCatching {
                prefs.awaitLoaded()
                watchDownloadManager.syncDirtyResumePositions()
            }
        }
    }

    fun createRootSignerBridge(
        activityProvider: () -> FragmentActivity?,
    ): RootSignerBridge = object : RootSignerBridge {
        override fun deviceFingerprint(): String? = biometricSigner.info()?.fingerprint

        override suspend fun enrollmentKey(replaceInvalid: Boolean): EnrollmentKey {
            check(biometricSigner.biometricStatus(appContext) == BiometricStatus.OK) {
                "Set up a strong biometric in Android settings and try again."
            }
            val key = if (replaceInvalid) biometricSigner.create() else biometricSigner.info() ?: biometricSigner.create()
            prefs.setDeviceFingerprint(key.fingerprint)
            return EnrollmentKey(key.fingerprint, key.publicKeyPem)
        }

        override fun hasKey(): Boolean = biometricSigner.exists()

        override suspend fun signDecision(decision: Decision, request: RootRequest): SignOutcome {
            val activity = activityProvider()
                ?: return SignOutcome.Error("Biometric prompt requires an active window.")
            val rootDecision = when (decision) {
                Decision.APPROVE -> RootDecision.APPROVE
                Decision.DENY -> RootDecision.DENY
            }
            val approvalReq = RootApprovalRequest(
                id = request.id,
                nonce = request.nonce,
                expires = request.expires.toLong(),
                argv = request.argv,
                timeout = request.timeout,
                reason = request.reason,
                snapSha256 = request.snapSha256.orEmpty(),
            )
            return when (val out = biometricSigner.approveRoot(activity, rootDecision, approvalReq)) {
                is RootSignOutcome.Signed -> SignOutcome.Signed(out.signatureBase64)
                is RootSignOutcome.Cancelled -> SignOutcome.Cancelled
                is RootSignOutcome.NeedsReenroll -> SignOutcome.Error(out.message, requiresReenroll = true)
                is RootSignOutcome.Lockout -> SignOutcome.Error(out.message, requiresReenroll = false)
                is RootSignOutcome.Failure -> SignOutcome.Error(out.message, requiresReenroll = false)
            }
        }
    }

    fun createSettingsPlatformBridge(
        activityProvider: () -> FragmentActivity?,
    ): SettingsPlatformBridge = object : SettingsPlatformBridge {
        override val apkUpdateState: StateFlow<ApkUpdateState>
            get() = apkUpdater.state

        override fun currentVersionName(): String = apkUpdater.installedVersion().first

        override fun currentVersionCode(): Int = apkUpdater.installedVersion().second.toInt()

        override fun keyringVaultSupported(): Boolean =
            biometricSigner.biometricStatus(appContext) == BiometricStatus.OK

        override fun keyringHasSaved(): Boolean = keyringVault.hasSaved(appContext)

        override suspend fun keyringSave(password: String): VaultResult {
            val activity = activityProvider()
                ?: return VaultResult.Error("Biometric prompt requires an active window.")
            return when (val res = keyringVault.save(activity, appContext, password)) {
                is KeyringSaveResult.Saved -> VaultResult.Success()
                is KeyringSaveResult.Failure -> if (res.cancelled) {
                    VaultResult.Cancelled
                } else {
                    VaultResult.Error(res.message, invalidated = res.invalidated)
                }
            }
        }

        override suspend fun keyringDecrypt(): VaultResult {
            val activity = activityProvider()
                ?: return VaultResult.Error("Biometric prompt requires an active window.")
            return keyringVault.decrypt(activity, appContext).fold(
                onSuccess = { plaintext -> VaultResult.Success(plaintext) },
                onFailure = { err ->
                    val pe = err as? PlatformException
                    when (pe?.code) {
                        "E_CANCELLED" -> VaultResult.Cancelled
                        "E_KEY_INVALIDATED", "E_NO_KEY" -> VaultResult.Error(
                            message = pe.message.ifBlank {
                                "Saved keyring password is no longer usable. Save it again."
                            },
                            invalidated = true,
                        )
                        else -> VaultResult.Error(pe?.message ?: err.message ?: "Biometric unlock failed.")
                    }
                },
            )
        }

        override fun keyringForget() {
            keyringVault.forget(appContext)
        }

        override fun fcmDiagnostics(): FcmDiagnostics {
            val st = pushManager.status(appContext)
            return FcmDiagnostics(
                notificationsEnabled = st.notificationsEnabled,
                token = st.token,
                error = st.error,
            )
        }

        override suspend fun registerFcmToken(): Boolean {
            prefs.awaitLoaded()
            val result = pushManager.register(appContext, apiClient.okHttpClient)
            syncPushResultToPrefs(result)
            return result is PushRegisterResult.Success
        }

        override fun openNotificationSettings() {
            pushManager.openNotificationSettings(appContext)
        }

        override fun loadCrashReports(): List<CrashReportEntry> {
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            return crashReporter.pending(appContext).map { report ->
                val tsMs = if (report.ts > 0.0) (report.ts * 1000.0).toLong() else 0L
                val formattedTs = if (tsMs > 0L) fmt.format(Date(tsMs)) else "Unknown time"
                val summary = listOfNotNull(
                    report.kind.takeIf { it.isNotBlank() },
                    report.where.takeIf { it.isNotBlank() },
                    report.reason.takeIf { it.isNotBlank() },
                ).joinToString(" · ").ifBlank { "Crash report" }
                CrashReportEntry(
                    id = report.id,
                    timestamp = formattedTs,
                    summary = summary,
                    stackTrace = report.text,
                )
            }
        }

        override fun clearCrashReports() {
            crashReporter.clearAll(appContext)
        }

        override fun downloadAndInstallApk(apkUrl: String) {
            appScope.launch(Dispatchers.IO) {
                apkInstallCoordinator.startOrInstall(apkUrl)
            }
        }
    }
}

/**
 * Application entry point holding [container] and configuring Coil 3 to share [PcApiClient.okHttpClient].
 */
class PcControlApp : Application(), SingletonImageLoader.Factory, WatchHostApplication {

    lateinit var container: AppContainer
        private set

    val prefs: AppPrefs
        get() = container.prefs

    val cache: LocalCache
        get() = container.cache

    val apiClient: PcApiClient
        get() = container.apiClient

    override val watchDownloadManager: WatchDownloadManager
        get() = container.watchDownloadManager

    override val voiceChatManager: VoiceChatManager
        get() = container.voiceChatManager

    override val tvRemoteRepository: TvRemoteRepository
        get() = container.tvRemoteRepository

    override val appScope: CoroutineScope
        get() = container.appScope

    override val watchNotificationSmallIconRes: Int
        get() = R.drawable.ic_stat_pc

    override fun createWatchLaunchIntent(destination: WatchNotificationDestination): Intent {
        val uri = when (destination) {
            WatchNotificationDestination.WATCH_HOME -> "pccontrol://seerr"
            WatchNotificationDestination.OFFLINE_DOWNLOADS -> "pccontrol://watch"
            WatchNotificationDestination.TV_REMOTE -> "pccontrol://tv-remote"
        }
        return Intent(Intent.ACTION_VIEW, Uri.parse(uri))
            .setPackage(packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        CrashReporter.install(this)
        WebRtcRuntime.onAppStart(this)
        container = AppContainer(this)
        container.startBackgroundTasks()
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader =
        ImageLoader.Builder(context)
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizePercent(context, 0.25)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(context.cacheDir.resolve("coil_image_cache"))
                    .maxSizeBytes(200L * 1024L * 1024L)
                    .build()
            }
            .components {
                add(JellyfinImageCacheKeyInterceptor())
                add(
                    OkHttpNetworkFetcherFactory(
                        callFactory = { container.apiClient.okHttpClient },
                    ),
                )
            }
            .crossfade(true)
            .build()

    /**
     * Normalizes Jellyfin image proxy URLs to path+query (stripping Cloudflare vs Tailscale origin)
     * so posters, backdrops, and ClearLogos stay cached across Wi-Fi / Tailscale transport switches.
     */
    private class JellyfinImageCacheKeyInterceptor : Interceptor {
        override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
            val req = chain.request
            val normalizedKey = normalizeJellyfinImageCacheKey(req.data)
            val effectiveReq = if (
                normalizedKey != null &&
                (req.memoryCacheKey == null || req.diskCacheKey == null)
            ) {
                req.newBuilder()
                    .memoryCacheKey(req.memoryCacheKey ?: normalizedKey)
                    .diskCacheKey(req.diskCacheKey ?: normalizedKey)
                    .build()
            } else {
                req
            }
            return chain.withRequest(effectiveReq).proceed()
        }

        private fun normalizeJellyfinImageCacheKey(data: Any): String? {
            val raw = when (data) {
                is String -> data
                is coil3.Uri -> data.toString()
                is android.net.Uri -> data.toString()
                else -> return null
            }
            val idx = raw.indexOf("/pc/api/jellyfin/image/")
            if (idx < 0) return null
            return "jf:${raw.substring(idx)}"
        }
    }

    companion object {
        lateinit var instance: PcControlApp
            private set
    }
}
