package com.neekhar.pccontrol.feature.downloads

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.neekhar.pccontrol.core.network.ApiResult
import com.neekhar.pccontrol.core.network.PcApiClient
import com.neekhar.pccontrol.core.network.SseMessage
import com.neekhar.pccontrol.core.storage.LocalCache
import com.neekhar.pccontrol.feature.home.CancelSpaceJobResponse
import com.neekhar.pccontrol.feature.home.DriveStatusResponse
import com.neekhar.pccontrol.feature.home.SpaceJobsSsePayload
import com.neekhar.pccontrol.feature.home.TransferJob
import com.neekhar.pccontrol.feature.home.activeTransferJobs
import com.neekhar.pccontrol.feature.home.mergeEnqueuedJobs
import com.neekhar.pccontrol.feature.home.visibleDownloadDriveJobs
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString

@Immutable
data class DownloadsUiState(
    val baseUrl: String = "",
    val data: DownloadsAllResponse? = null,
    val driveJobs: List<TransferJob> = emptyList(),
    val error: String? = null,
    val isRefreshing: Boolean = false,
    val busyTorrentHash: String? = null,
    val cancellingJobId: String? = null,
    val retryingArrApp: String? = null,
    val jellyfinBusy: Boolean = false,
    val jellyfinRefreshed: Boolean = false,
) {
    val torrents: List<TorrentItem> get() = data?.torrents.orEmpty()
    val hasStuckArr: Boolean
        get() = (data?.radarr?.needsAction ?: 0) > 0 || (data?.sonarr?.needsAction ?: 0) > 0
    val visibleDriveJobs: List<TransferJob> get() = visibleDownloadDriveJobs(driveJobs)
    val activeDriveJobs: List<TransferJob> get() = activeTransferJobs(driveJobs)
    val activeDriveSpeedBps: Double
        get() = activeDriveJobs.sumOf { if (it.status == "copying" && it.speedBps > 0.0) it.speedBps else 0.0 }
}

class DownloadsViewModel(
    private val api: PcApiClient,
    private val cache: LocalCache,
    private val canWrite: Boolean = true,
    private val canSpace: Boolean = true,
) : ViewModel() {

    private val _uiState = MutableStateFlow(DownloadsUiState(baseUrl = api.baseUrl))
    val uiState: StateFlow<DownloadsUiState> = _uiState.asStateFlow()

    private val driveSeq = AtomicLong(0L)
    private var sseJob: Job? = null

    init {
        viewModelScope.launch {
            val cached = withContext(Dispatchers.IO) { loadCachedInitialState() }
            _uiState.update { cur ->
                cur.copy(
                    data = cur.data ?: cached.data,
                    driveJobs = if (driveSeq.get() == 0L) cached.driveJobs else cur.driveJobs,
                )
            }
        }
    }

    private fun loadCachedInitialState(): DownloadsUiState {
        val cachedDownloads = cache.get<DownloadsAllResponse>(CACHE_DOWNLOADS_ALL)
        val cachedDriveJobs = if (canSpace) {
            cache.get<DriveStatusResponse>(CACHE_SPACE_DRIVE)?.jobs
                ?: cache.get<List<TransferJob>>(CACHE_DRIVE_JOBS)
                ?: emptyList()
        } else {
            emptyList()
        }
        return DownloadsUiState(
            baseUrl = api.baseUrl,
            data = cachedDownloads,
            driveJobs = cachedDriveJobs,
        )
    }

    fun onResume() {
        _uiState.update { it.copy(baseUrl = api.baseUrl) }
        startUnifiedStream()
    }

    fun onPause() {
        sseJob?.cancel()
        sseJob = null
    }

    fun refresh() {
        if (_uiState.value.isRefreshing) return
        viewModelScope.launch {
            _uiState.update { it.copy(isRefreshing = true, baseUrl = api.baseUrl) }
            try {
                coroutineScope {
                    val d = async { fetchDownloadsAll() }
                    val j = if (canSpace) async { fetchDriveJobs() } else null
                    d.await()
                    j?.await()
                }
            } finally {
                _uiState.update { it.copy(isRefreshing = false) }
            }
        }
    }

    fun togglePause(item: TorrentItem) {
        if (!canWrite || _uiState.value.busyTorrentHash != null) return
        viewModelScope.launch {
            _uiState.update { it.copy(busyTorrentHash = item.hash) }
            val path = if (item.paused) "/pc/api/downloads/resume" else "/pc/api/downloads/pause"
            when (
                val res = api.postJson<TorrentHashRequest, OkResponse>(
                    pathOrUrl = path,
                    body = TorrentHashRequest(hash = item.hash),
                )
            ) {
                is ApiResult.Success -> _uiState.update { it.copy(error = null) }
                is ApiResult.Error -> _uiState.update { it.copy(error = res.message) }
            }
            _uiState.update { it.copy(busyTorrentHash = null) }
        }
    }

    fun deleteTorrent(hash: String, deleteFiles: Boolean) {
        if (!canWrite || _uiState.value.busyTorrentHash != null) return
        viewModelScope.launch {
            _uiState.update { it.copy(busyTorrentHash = hash) }
            when (
                val res = api.postJson<TorrentDeleteRequest, OkResponse>(
                    pathOrUrl = "/pc/api/downloads/delete",
                    body = TorrentDeleteRequest(hash = hash, deleteFiles = deleteFiles),
                )
            ) {
                is ApiResult.Success -> _uiState.update { it.copy(error = null) }
                is ApiResult.Error -> _uiState.update { it.copy(error = res.message) }
            }
            _uiState.update { it.copy(busyTorrentHash = null) }
        }
    }

    fun cancelDriveJob(jobId: String) {
        if (!canSpace || _uiState.value.cancellingJobId != null) return
        viewModelScope.launch {
            _uiState.update { it.copy(cancellingJobId = jobId) }
            val encoded = URLEncoder.encode(jobId, "UTF-8")
            when (
                val res = api.postJson<CancelSpaceJobResponse>(
                    pathOrUrl = "/pc/api/space/jobs/$encoded/cancel",
                    bodyJson = "{}",
                    timeoutMs = 15_000L,
                )
            ) {
                is ApiResult.Success -> {
                    val updated = res.data.job
                    if (updated != null) {
                        driveSeq.incrementAndGet()
                        _uiState.update { cur ->
                            val merged = mergeEnqueuedJobs(cur.driveJobs, listOf(updated))
                            cur.copy(driveJobs = merged, error = null)
                        }
                    }
                }
                is ApiResult.Error -> {
                    _uiState.update { it.copy(error = res.message) }
                }
            }
            _uiState.update { it.copy(cancellingJobId = null) }
        }
    }

    fun retryArrImport(app: String) {
        if (!canWrite || _uiState.value.retryingArrApp != null) return
        viewModelScope.launch {
            _uiState.update { it.copy(retryingArrApp = app) }
            when (
                val res = api.postJson<ArrRetryRequest, OkResponse>(
                    pathOrUrl = "/pc/api/arr/retry",
                    body = ArrRetryRequest(app = app),
                )
            ) {
                is ApiResult.Success -> _uiState.update { it.copy(error = null) }
                is ApiResult.Error -> _uiState.update { it.copy(error = res.message) }
            }
            _uiState.update { it.copy(retryingArrApp = null) }
        }
    }

    fun refreshJellyfinLibrary() {
        if (_uiState.value.jellyfinBusy) return
        viewModelScope.launch {
            _uiState.update { it.copy(jellyfinBusy = true, jellyfinRefreshed = false) }
            when (
                val res = api.postJson<OkResponse>(
                    pathOrUrl = "/pc/api/jellyfin/refresh",
                    bodyJson = "{}",
                )
            ) {
                is ApiResult.Success -> {
                    _uiState.update { it.copy(jellyfinBusy = false, jellyfinRefreshed = true, error = null) }
                    delay(2_500L)
                    _uiState.update { it.copy(jellyfinRefreshed = false) }
                }
                is ApiResult.Error -> {
                    _uiState.update { it.copy(jellyfinBusy = false, error = res.message) }
                }
            }
        }
    }

    private fun startUnifiedStream() {
        if (sseJob?.isActive == true) return
        val streamUrl = if (canSpace) {
            "/pc/api/stream?topics=downloads,space_jobs"
        } else {
            "/pc/api/stream?topics=downloads"
        }
        sseJob = viewModelScope.launch {
            api.sseStatusFlow(
                url = streamUrl,
                initialRetryMs = 1_500L,
                maxRetryMs = 20_000L,
            )
                .catch { e ->
                    _uiState.update { it.copy(error = e.message ?: "Downloads stream disconnected") }
                }
                .collect { msg ->
                    when (msg) {
                        is SseMessage.Connected -> {
                            _uiState.update { it.copy(error = null) }
                        }
                        is SseMessage.Reconnecting -> {
                            _uiState.update { it.copy(error = msg.error ?: "Reconnecting to downloads…") }
                        }
                        is SseMessage.Event -> {
                            when (msg.event.event) {
                                "downloads" -> {
                                    val payload = withContext(Dispatchers.Default) {
                                        runCatching { api.json.decodeFromString<DownloadsAllResponse>(msg.event.data) }.getOrNull()
                                    } ?: return@collect
                                    _uiState.update { it.copy(data = payload, error = null) }
                                    cache.putAsync(CACHE_DOWNLOADS_ALL, payload)
                                }
                                "space_jobs", "snapshot", "jobs" -> {
                                    val payload = withContext(Dispatchers.Default) {
                                        runCatching { api.json.decodeFromString<SpaceJobsSsePayload>(msg.event.data) }.getOrNull()
                                    } ?: return@collect
                                    driveSeq.incrementAndGet()
                                    _uiState.update { it.copy(driveJobs = payload.jobs) }
                                    cache.putAsync(CACHE_DRIVE_JOBS, payload.jobs)
                                }
                            }
                        }
                    }
                }
        }
    }

    private suspend fun fetchDownloadsAll() {
        when (val res = api.getJson<DownloadsAllResponse>("/pc/api/downloads/all", timeoutMs = 15_000L)) {
            is ApiResult.Success -> {
                cache.putAsync(CACHE_DOWNLOADS_ALL, res.data)
                _uiState.update { it.copy(data = res.data, error = null) }
            }
            is ApiResult.Error -> {
                _uiState.update { it.copy(error = res.message) }
            }
        }
    }

    private suspend fun fetchDriveJobs() {
        val seqBefore = driveSeq.get()
        val res = api.getJson<SpaceJobsSsePayload>("/pc/api/space/jobs", timeoutMs = 8_000L)
        if (res is ApiResult.Success) {
            if (driveSeq.compareAndSet(seqBefore, seqBefore + 1L)) {
                _uiState.update { it.copy(driveJobs = res.data.jobs) }
                cache.putAsync(CACHE_DRIVE_JOBS, res.data.jobs)
            }
        }
    }

    override fun onCleared() {
        onPause()
        super.onCleared()
    }

    companion object {
        private const val CACHE_DOWNLOADS_ALL = "downloads:all"
        private const val CACHE_SPACE_DRIVE = "space:drive"
        private const val CACHE_DRIVE_JOBS = "home:driveJobs"

        fun factory(
            api: PcApiClient,
            cache: LocalCache,
            canWrite: Boolean = true,
            canSpace: Boolean = true,
        ): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return DownloadsViewModel(api, cache, canWrite = canWrite, canSpace = canSpace) as T
                }
            }
    }
}
