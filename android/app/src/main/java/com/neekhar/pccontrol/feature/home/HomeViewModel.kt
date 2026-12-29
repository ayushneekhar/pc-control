package com.neekhar.pccontrol.feature.home

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.neekhar.pccontrol.core.network.PcApiClient
import com.neekhar.pccontrol.core.network.getOrNull
import com.neekhar.pccontrol.core.storage.LocalCache
import com.neekhar.pccontrol.feature.system.HealthResponse
import com.neekhar.pccontrol.feature.system.VitalsResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString

@Immutable
data class HomeUiState(
    val baseUrl: String = "",
    val info: InfoResponse? = null,
    val vitals: VitalsResponse? = null,
    val health: HealthResponse? = null,
    val routes: List<RouteItem> = emptyList(),
    val detectState: DetectState? = null,
    val downloads: DownloadsReply? = null,
    val driveJobs: List<TransferJob> = emptyList(),
    val catCam: CatCamState = CatCamState(enabled = false),
    val keyring: KeyringStatus? = null,
    val scrapbook: ScrapbookSummary? = null,
    val loaded: Boolean = false,
    val offlineError: Boolean = false,
    val isRefreshing: Boolean = false,
) {
    val catCamEnabled: Boolean get() = catCam.enabled
    val isOffline: Boolean get() = loaded && offlineError
    val problemCount: Int get() = health?.problems?.size ?: 0
    val transfersSummary: HomeTransfersSummary
        get() = summarizeHomeTransfers(downloads, driveJobs)
    val latestSighting: CatSighting?
        get() = lastCatSighting(detectState)
    val hddFreeBytes: Long?
        get() = health?.disks?.disks
            ?.firstOrNull { it.kind.equals("HDD", ignoreCase = true) }
            ?.let { (it.total - it.used).coerceAtLeast(0L) }
}

class HomeViewModel(
    private val api: PcApiClient,
    private val cache: LocalCache,
    private val isMember: Boolean = false,
    userId: String = "",
) : ViewModel() {
    private val scrapbookCache = "home:scrapbook:$userId"

    private val _uiState = MutableStateFlow(HomeUiState(baseUrl = api.baseUrl))
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    private var sseJobsJob: Job? = null
    private var receivedJobs = false
    private var refreshJob: Job? = null

    init {
        viewModelScope.launch {
            hydrateFromCache()
        }
    }

    private suspend fun hydrateFromCache() {
        val cached = withContext(Dispatchers.IO) {
            val cachedInfo = cache.get<InfoResponse>(CACHE_INFO)
            val cachedRoutes = cache.get<List<RouteItem>>(CACHE_ROUTES).orEmpty()
            val cachedDownloads = cache.get<DownloadsReply>(CACHE_DOWNLOADS)
            val cachedScrapbook = cache.get<ScrapbookSummary>(scrapbookCache)
            if (isMember) {
                HomeUiState(
                    baseUrl = api.baseUrl,
                    info = cachedInfo,
                    routes = cachedRoutes,
                    downloads = cachedDownloads,
                    catCam = CatCamState(enabled = false),
                    scrapbook = cachedScrapbook,
                )
            } else {
                val cachedVitals = cache.get<VitalsResponse>(CACHE_VITALS)
                val cachedHealth = cache.get<HealthResponse>(CACHE_HEALTH)
                val cachedDet = cache.get<DetectState>(CACHE_DET)
                val cachedCatCam = cache.get<CatCamState>(CACHE_CATCAM) ?: CatCamState(enabled = false)
                val cachedJobs = cache.get<List<TransferJob>>(CACHE_DRIVE_JOBS)
                    ?: cache.get<DriveStatusResponse>(CACHE_SPACE_DRIVE)?.jobs
                    ?: emptyList()
                HomeUiState(
                    baseUrl = api.baseUrl,
                    info = cachedInfo,
                    vitals = cachedVitals,
                    health = cachedHealth,
                    routes = cachedRoutes,
                    detectState = cachedDet,
                    downloads = cachedDownloads,
                    driveJobs = cachedJobs,
                    catCam = cachedCatCam,
                    scrapbook = cachedScrapbook,
                )
            }
        }
        _uiState.update { cur ->
            if (cur.loaded) {
                cur
            } else {
                cur.copy(
                    info = cur.info ?: cached.info,
                    vitals = cur.vitals ?: cached.vitals,
                    health = cur.health ?: cached.health,
                    routes = cur.routes.ifEmpty { cached.routes },
                    detectState = cur.detectState ?: cached.detectState,
                    downloads = cur.downloads ?: cached.downloads,
                    driveJobs = if (receivedJobs) cur.driveJobs else cached.driveJobs,
                    catCam = cached.catCam,
                    scrapbook = cur.scrapbook ?: cached.scrapbook,
                )
            }
        }
    }

    fun onResume() {
        _uiState.update { it.copy(baseUrl = api.baseUrl) }
        if (!isMember) {
            // Immediately reflect any Cat Cams toggle changed in Settings before network fetch finishes
            viewModelScope.launch {
                val cachedCam = withContext(Dispatchers.IO) { cache.get<CatCamState>(CACHE_CATCAM) }
                if (cachedCam != null) {
                    _uiState.update { it.copy(catCam = cachedCam) }
                }
            }
        }
        refresh(isPullToRefresh = false)
        if (!isMember) {
            startSpaceJobsStream()
        }
    }

    fun onPause() {
        sseJobsJob?.cancel()
        sseJobsJob = null
    }

    fun refresh(isPullToRefresh: Boolean = true) {
        if (refreshJob?.isActive == true && !isPullToRefresh) return
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            if (isPullToRefresh) {
                _uiState.update { it.copy(isRefreshing = true, baseUrl = api.baseUrl) }
            }
            try {
                fetchAll()
            } finally {
                if (isPullToRefresh) {
                    _uiState.update { it.copy(isRefreshing = false) }
                }
            }
        }
    }

    private suspend fun fetchAll() = coroutineScope {
        launch { fetchScrapbook() }
        if (isMember) {
            val infoDef = async { api.getJson<InfoResponse>("/pc/api/info").getOrNull() }
            val routesDef = async { api.getJson<RoutesResponse>("/pc/api/routes").getOrNull() }
            val downloadsDef = async { api.getJson<DownloadsReply>("/pc/api/downloads").getOrNull() }

            val info = infoDef.await()
            val routesResp = routesDef.await()
            val downloads = downloadsDef.await()
            val visibleRoutes = routesResp?.routes?.filter { !it.hidden }

            val offline = info == null && routesResp == null && downloads == null
            _uiState.update { cur ->
                cur.copy(
                    baseUrl = api.baseUrl,
                    info = info ?: cur.info,
                    vitals = null,
                    health = null,
                    routes = visibleRoutes ?: cur.routes,
                    detectState = null,
                    downloads = downloads ?: cur.downloads,
                    driveJobs = emptyList(),
                    catCam = CatCamState(enabled = false),
                    keyring = null,
                    loaded = true,
                    offlineError = offline,
                )
            }
            if (info != null) cache.putAsync(CACHE_INFO, info)
            if (visibleRoutes != null) cache.putAsync(CACHE_ROUTES, visibleRoutes)
            if (downloads != null) cache.putAsync(CACHE_DOWNLOADS, downloads)
            return@coroutineScope
        }

        val infoDef = async { api.getJson<InfoResponse>("/pc/api/info").getOrNull() }
        val vitalsDef = async { api.getJson<VitalsResponse>("/pc/api/vitals").getOrNull() }
        val healthDef = async { api.getJson<HealthResponse>("/pc/api/health").getOrNull() }
        val routesDef = async { api.getJson<RoutesResponse>("/pc/api/routes").getOrNull() }
        val downloadsDef = async { api.getJson<DownloadsReply>("/pc/api/downloads").getOrNull() }
        val catCamDef = async { api.getJson<CatCamState>("/pc/api/catcam").getOrNull() }
        val keyringDef = async { api.getJson<KeyringStatus>("/pc/api/keyring").getOrNull() }
        val detDef = async {
            if (catCamDef.await()?.enabled ?: _uiState.value.catCamEnabled) {
                api.getJson<DetectState>("/pc/api/detect/state").getOrNull()
            } else null
        }

        val info = infoDef.await()
        val vitals = vitalsDef.await()
        val health = healthDef.await()
        val routesResp = routesDef.await()
        val downloads = downloadsDef.await()
        val catCam = catCamDef.await()
        val keyring = keyringDef.await()

        val visibleRoutes = routesResp?.routes?.filter { !it.hidden }

        val offline = info == null && vitals == null && routesResp == null

        _uiState.update { cur ->
            cur.copy(
                baseUrl = api.baseUrl,
                info = info ?: cur.info,
                vitals = vitals ?: cur.vitals,
                health = health ?: cur.health,
                routes = visibleRoutes ?: cur.routes,
                detectState = if (catCam?.enabled == false) null else cur.detectState,
                downloads = downloads ?: cur.downloads,
                catCam = catCam ?: cur.catCam,
                keyring = keyring ?: cur.keyring,
                loaded = true,
                offlineError = offline,
            )
        }
        if (info != null) cache.putAsync(CACHE_INFO, info)
        if (vitals != null) cache.putAsync(CACHE_VITALS, vitals)
        if (health != null) cache.putAsync(CACHE_HEALTH, health)
        if (visibleRoutes != null) cache.putAsync(CACHE_ROUTES, visibleRoutes)
        if (downloads != null) cache.putAsync(CACHE_DOWNLOADS, downloads)
        if (catCam != null) cache.putAsync(CACHE_CATCAM, catCam)
        detDef.await()?.let { det ->
            _uiState.update { it.copy(detectState = det) }
            cache.putAsync(CACHE_DET, det)
        }
    }

    private suspend fun fetchScrapbook() {
        val summary = api.getJson<ScrapbookSummary>("/pc/api/scrapbook/summary").getOrNull() ?: return
        _uiState.update { it.copy(scrapbook = summary) }
        cache.putAsync(scrapbookCache, summary)
    }

    private fun startSpaceJobsStream() {
        sseJobsJob?.cancel()
        sseJobsJob = viewModelScope.launch {
            api.sseFlow("/pc/api/space/jobs/stream")
                .catch { /* sseFlow handles automatic reconnects; ignore terminal errors */ }
                .collect { event ->
                    if (event.event == "snapshot" || event.event == "jobs") {
                        val payload = withContext(Dispatchers.Default) {
                            runCatching { api.json.decodeFromString<SpaceJobsSsePayload>(event.data) }.getOrNull()
                        } ?: return@collect
                        if (receivedJobs && _uiState.value.driveJobs == payload.jobs) return@collect
                        receivedJobs = true
                        _uiState.update { it.copy(driveJobs = payload.jobs) }
                        cache.putAsync(CACHE_DRIVE_JOBS, payload.jobs)
                    }
                }
        }
    }

    override fun onCleared() {
        onPause()
        refreshJob?.cancel()
        super.onCleared()
    }

    companion object {
        private const val CACHE_INFO = "home:info"
        private const val CACHE_VITALS = "home:vitals"
        private const val CACHE_HEALTH = "health:report"
        private const val CACHE_ROUTES = "home:routes"
        private const val CACHE_DET = "home:det"
        private const val CACHE_DOWNLOADS = "home:downloads"
        private const val CACHE_CATCAM = "catcam:state"
        private const val CACHE_DRIVE_JOBS = "home:driveJobs"
        private const val CACHE_SPACE_DRIVE = "space:drive"

        fun factory(
            api: PcApiClient,
            cache: LocalCache,
            isMember: Boolean = false,
            userId: String = "",
        ): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return HomeViewModel(api, cache, isMember = isMember, userId = userId) as T
                }
            }
    }
}
