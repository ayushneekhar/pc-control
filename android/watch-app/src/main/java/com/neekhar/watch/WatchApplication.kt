package com.neekhar.watch

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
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
import com.neekhar.pccontrol.core.platform.ApkInstallCoordinator
import com.neekhar.pccontrol.core.platform.ApkRelease
import com.neekhar.pccontrol.core.platform.ApkUpdateState
import com.neekhar.pccontrol.core.platform.ApkUpdater
import com.neekhar.pccontrol.core.platform.CrashReporter
import com.neekhar.pccontrol.core.platform.InstallActionResult
import com.neekhar.pccontrol.core.platform.InstallLaunchResult
import com.neekhar.pccontrol.core.platform.PlatformPrefs
import com.neekhar.pccontrol.core.storage.AppPrefs
import com.neekhar.pccontrol.core.storage.LocalCache
import com.neekhar.pccontrol.feature.auth.AuthSessionManager
import com.neekhar.pccontrol.feature.seerr.SeerrRepository
import com.neekhar.pccontrol.feature.tvremote.TvRemoteRepository
import com.neekhar.pccontrol.feature.watch.WatchHostApplication
import com.neekhar.pccontrol.feature.watch.WatchNotificationDestination
import com.neekhar.pccontrol.feature.watch.downloads.WatchDownloadManager
import com.neekhar.pccontrol.feature.watch.player.WatchPlayerRepository
import com.neekhar.pccontrol.feature.watch.quickconnect.QuickConnectRepository
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayClient
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayManager
import com.neekhar.pccontrol.feature.watch.voice.RoomChatManager
import com.neekhar.pccontrol.feature.watch.voice.RoomChatProtocol
import com.neekhar.pccontrol.feature.watch.voice.VoiceChatManager
import com.neekhar.watch.platform.WatchNotifier
import com.neekhar.watch.platform.WatchPushManager
import com.neekhar.watch.platform.WatchPushRegisterResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/**
 * Application-scoped dependency container for the standalone Watch app.
 */
class WatchContainer(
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
    val pushManager: WatchPushManager = WatchPushManager
    val notifier: WatchNotifier = WatchNotifier
    val crashReporter: CrashReporter = CrashReporter
    val apkUpdater: ApkUpdater = ApkUpdater(
        context = appContext,
        githubRepo = WatchAppConfig.GITHUB_REPO,
        tagPrefix = WatchAppConfig.TAG_PREFIX,
        apkAssetName = WatchAppConfig.APK_ASSET_NAME,
        versionAssetName = WatchAppConfig.VERSION_ASSET_NAME,
    )

    @Volatile
    private var pendingInstallRelease: ApkRelease? = null

    private val apkInstallCoordinator: ApkInstallCoordinator = ApkInstallCoordinator(
        currentState = { apkUpdater.state.value },
        setError = { msg ->
            Log.w(TAG, "Watch APK update error: $msg")
            apkUpdater.reportError(msg)
        },
        resolveRelease = { apkUrl ->
            val overrideRelease = pendingInstallRelease
            val existingRelease = overrideRelease ?: when (val st = apkUpdater.state.value) {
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

    // Watch feature repositories & managers
    val seerrRepository: SeerrRepository = SeerrRepository(apiClient, cache)
    val watchPlayerRepository: WatchPlayerRepository = WatchPlayerRepository(apiClient)
    val tvRemoteRepository: TvRemoteRepository = TvRemoteRepository(apiClient)
    val quickConnectRepository: QuickConnectRepository = QuickConnectRepository(apiClient)
    val watchDownloadManager: WatchDownloadManager by lazy {
        WatchDownloadManager(
            context = appContext,
            api = apiClient,
            transportManager = transportManager,
            prefs = prefs,
        )
    }
    // Shared per-app-instance clientId so companion server dedupes reactions across /api/voice/ws & /api/room/ws
    val watchChannelClientId: String = RoomChatProtocol.generateClientId()

    private val voiceChatManagerLazy = lazy {
        VoiceChatManager(
            context = appContext,
            watchPlayerRepository = watchPlayerRepository,
            baseOkHttpClient = sharedOkHttpClient,
            prefs = prefs,
            appScope = appScope,
            clientId = watchChannelClientId,
        )
    }
    val voiceChatManager: VoiceChatManager get() = voiceChatManagerLazy.value

    private val roomChatManagerLazy = lazy {
        RoomChatManager.create(
            watchPlayerRepository = watchPlayerRepository,
            baseOkHttpClient = sharedOkHttpClient,
            prefs = prefs,
            appScope = appScope,
            clientId = watchChannelClientId,
        )
    }
    val roomChatManager: RoomChatManager get() = roomChatManagerLazy.value

    val syncPlayClient: SyncPlayClient by lazy {
        SyncPlayClient(
            baseOkHttpClient = watchPlayerRepository.okHttpClient(),
            scope = appScope,
            appVersion = BuildConfig.VERSION_NAME,
        )
    }

    val syncPlayManager: SyncPlayManager by lazy {
        SyncPlayManager(
            scope = appScope,
            client = syncPlayClient,
            bootstrapSession = { forceRefresh ->
                val deviceId = prefs.getOrCreateSyncPlayDeviceId()
                watchPlayerRepository.bootstrapSyncPlaySession(
                    deviceId = deviceId,
                    deviceName = SyncPlayClient.defaultDeviceName(),
                    forceRefresh = forceRefresh,
                )
            },
            fetchEnrichedGroups = { watchPlayerRepository.getSyncPlayGroups() },
        )
    }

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

    private suspend fun syncPushResultToPrefs(result: WatchPushRegisterResult) {
        when (result) {
            is WatchPushRegisterResult.Success -> prefs.setPushStatus(result.token, null)
            is WatchPushRegisterResult.Failure -> prefs.setPushStatus(
                PlatformPrefs.pushToken(appContext),
                result.error,
            )
        }
    }

    suspend fun registerPushToken(): WatchPushRegisterResult {
        prefs.awaitLoaded()
        val result = pushManager.register(appContext, apiClient.okHttpClient)
        syncPushResultToPrefs(result)
        return result
    }

    fun downloadAndInstallApk(apkUrl: String, releaseOverride: ApkRelease? = null) {
        pendingInstallRelease = releaseOverride
        appScope.launch(Dispatchers.IO) {
            apkInstallCoordinator.startOrInstall(apkUrl)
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
                watchDownloadManager.syncDirtyResumePositions()
                watchDownloadManager.runSmartDownloadsMaintenance(seerrRepository = seerrRepository)
            }
        }
    }

    companion object {
        private const val TAG = "WatchApp"
    }
}

/**
 * Application entry point for standalone Watch (`com.neekhar.watch`), implementing
 * [WatchHostApplication] for `:feature-watch` foreground services and configuring Coil 3 to share
 * [PcApiClient.okHttpClient] with transport-independent Jellyfin image cache keys.
 */
class WatchApplication : Application(), SingletonImageLoader.Factory, WatchHostApplication {

    lateinit var container: WatchContainer
        private set

    override val watchDownloadManager: WatchDownloadManager
        get() = container.watchDownloadManager

    override val voiceChatManager: VoiceChatManager
        get() = container.voiceChatManager

    override val tvRemoteRepository: TvRemoteRepository
        get() = container.tvRemoteRepository

    override val appScope: CoroutineScope
        get() = container.appScope

    override val watchNotificationSmallIconRes: Int
        get() = R.drawable.ic_stat_watch

    override fun createWatchLaunchIntent(destination: WatchNotificationDestination): Intent {
        val uri = when (destination) {
            WatchNotificationDestination.WATCH_HOME -> "${WatchAppConfig.DEEP_LINK_SCHEME}://watch"
            WatchNotificationDestination.OFFLINE_DOWNLOADS -> "${WatchAppConfig.DEEP_LINK_SCHEME}://downloads"
            WatchNotificationDestination.TV_REMOTE -> "${WatchAppConfig.DEEP_LINK_SCHEME}://remote"
        }
        return Intent(Intent.ACTION_VIEW, Uri.parse(uri))
            .setPackage(packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        CrashReporter.install(this)
        container = WatchContainer(this)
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
     * so posters, backdrops, and ClearLogos stay cached across Wi-Fi / Tailscale switches.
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
        lateinit var instance: WatchApplication
            private set
    }
}
