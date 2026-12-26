package com.neekhar.pccontrol.feature.system

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.neekhar.pccontrol.core.network.PcApiClient
import com.neekhar.pccontrol.core.network.SseMessage
import com.neekhar.pccontrol.core.storage.LocalCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString

class VitalsViewModel(
    private val api: PcApiClient,
    private val cache: LocalCache,
) : ViewModel() {

    private val _uiState = MutableStateFlow(VitalsUiState())
    val uiState: StateFlow<VitalsUiState> = _uiState.asStateFlow()

    private var pollingJob: Job? = null
    private var staleJob: Job? = null
    private var lastCachePersistMs = 0L
    private var streamHasProcs = false

    init {
        viewModelScope.launch {
            val cached = withContext(Dispatchers.IO) { cache.get<VitalsResponse>(CACHE_KEY) }
            if (cached != null) {
                _uiState.update { cur ->
                    if (cur.vitals != null) cur else cur.copy(
                        vitals = cached,
                        history = cached.hist.takeLast(MAX_HISTORY),
                    )
                }
            }
        }
    }

    fun startPolling() {
        val wantProcs = _uiState.value.showProcesses
        if (pollingJob?.isActive == true && streamHasProcs == wantProcs) return
        pollingJob?.cancel()
        streamHasProcs = wantProcs
        val path = if (wantProcs) "/pc/api/vitals/stream?procs=1" else "/pc/api/vitals/stream"
        pollingJob = viewModelScope.launch {
            api.sseStatusFlow(
                url = path,
                initialRetryMs = 1_500L,
                maxRetryMs = 20_000L,
            ).catch { e ->
                _uiState.update { it.copy(error = e.message ?: "Vitals stream disconnected", isLive = false) }
            }.collect { msg ->
                when (msg) {
                    is SseMessage.Connected -> {
                        _uiState.update { it.copy(error = null) }
                    }
                    is SseMessage.Reconnecting -> {
                        _uiState.update { cur ->
                            cur.copy(
                                error = if (cur.vitals == null) msg.error else cur.error,
                                isLive = false,
                            )
                        }
                    }
                    is SseMessage.Event -> {
                        if (msg.event.event != "vitals") return@collect
                        val data = withContext(Dispatchers.Default) {
                            runCatching { api.json.decodeFromString<VitalsResponse>(msg.event.data) }.getOrNull()
                        } ?: return@collect
                        applyVitalsSample(data)
                    }
                }
            }
        }
    }

    private fun applyVitalsSample(data: VitalsResponse) {
        val prev = _uiState.value.history
        val nextHist = when {
            data.hist.size > 1 -> data.hist.takeLast(MAX_HISTORY)
            data.hist.size == 1 -> {
                val point = data.hist.first()
                if (prev.isEmpty() || prev.last().t != point.t) {
                    (prev + point).takeLast(MAX_HISTORY)
                } else {
                    prev
                }
            }
            else -> prev
        }
        val nowMs = System.currentTimeMillis()
        val sample = data.t.takeIf { it > 0 } ?: nextHist.lastOrNull()?.t ?: 0.0
        val ageMs = (nowMs - (sample * 1000).toLong()).coerceAtLeast(0L)
        val freshFor = (3 * POLL_INTERVAL_MS - ageMs).coerceAtLeast(0L)
        staleJob?.cancel()
        if (freshFor > 0) {
            staleJob = viewModelScope.launch {
                delay(freshFor)
                _uiState.update { it.copy(isLive = false) }
            }
        }
        if (nowMs - lastCachePersistMs >= CACHE_PERSIST_INTERVAL_MS) {
            lastCachePersistMs = nowMs
            viewModelScope.launch {
                cache.putAsync(CACHE_KEY, data.copy(hist = nextHist, procs = null))
            }
        }
        _uiState.update { cur ->
            cur.copy(
                vitals = data,
                history = nextHist,
                error = null,
                isLive = freshFor > 0,
            )
        }
    }

    fun stopPolling() {
        if (pollingJob == null) return
        pollingJob?.cancel()
        pollingJob = null
        staleJob?.cancel()
        _uiState.update { it.copy(isLive = false) }
        val cur = _uiState.value
        val latest = cur.vitals
        if (latest != null) {
            lastCachePersistMs = System.currentTimeMillis()
            viewModelScope.launch {
                cache.putAsync(CACHE_KEY, latest.copy(hist = cur.history, procs = null))
            }
        }
    }

    fun toggleProcesses(enabled: Boolean) {
        val wasActive = pollingJob?.isActive == true
        _uiState.update { it.copy(showProcesses = enabled) }
        if (wasActive && streamHasProcs != enabled) {
            startPolling()
        }
    }

    fun setProcessQuery(query: String) {
        _uiState.update { it.copy(processQuery = query) }
    }

    fun selectSort(key: ProcessSortKey) {
        _uiState.update { cur ->
            if (cur.sortKey == key) {
                cur.copy(sortDescending = !cur.sortDescending)
            } else {
                cur.copy(sortKey = key, sortDescending = key.defaultDescending)
            }
        }
    }

    override fun onCleared() {
        stopPolling()
        super.onCleared()
    }

    companion object {
        private const val POLL_INTERVAL_MS = 2_000L
        private const val CACHE_PERSIST_INTERVAL_MS = 30_000L
        private const val MAX_HISTORY = 300
        private const val CACHE_KEY = "vitals:snapshot"

        fun factory(api: PcApiClient, cache: LocalCache): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return VitalsViewModel(api, cache) as T
                }
            }
    }
}
