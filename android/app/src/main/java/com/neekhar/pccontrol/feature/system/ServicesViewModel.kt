package com.neekhar.pccontrol.feature.system

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.neekhar.pccontrol.core.network.ApiResult
import com.neekhar.pccontrol.core.network.PcApiClient
import com.neekhar.pccontrol.core.network.SseMessage
import com.neekhar.pccontrol.core.network.getOrNull
import com.neekhar.pccontrol.core.storage.LocalCache
import com.neekhar.pccontrol.feature.home.CatCamState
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

class ServicesViewModel(
    private val api: PcApiClient,
    private val cache: LocalCache,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ServicesUiState())
    val uiState: StateFlow<ServicesUiState> = _uiState.asStateFlow()

    private var pollingJob: Job? = null

    private var receivedCamState = false

    init {
        viewModelScope.launch {
            val health = cache.getAsync<HealthResponse>(CACHE_HEALTH)
            val cam = cache.getAsync<CatCamState>(CACHE_CATCAM)
            _uiState.update { cur ->
                cur.copy(
                    health = cur.health ?: health,
                    catCamEnabled = if (receivedCamState) cur.catCamEnabled else cam?.enabled ?: cur.catCamEnabled,
                )
            }
        }
    }

    fun startPolling() {
        if (pollingJob?.isActive == true) return
        pollingJob = viewModelScope.launch {
            launch cam@{
                val catCam = api.getJson<CatCamState>("/pc/api/catcam").getOrNull() ?: return@cam
                receivedCamState = true
                _uiState.update { it.copy(catCamEnabled = catCam.enabled) }
                cache.putAsync(CACHE_CATCAM, catCam)
            }
            api.sseStatusFlow(
                url = "/pc/api/stream?topics=services",
                initialRetryMs = 1_500L,
                maxRetryMs = 20_000L,
            ).catch { e ->
                _uiState.update { it.copy(error = e.message ?: "Services stream disconnected") }
            }.collect { msg ->
                when (msg) {
                    is SseMessage.Connected -> {
                        _uiState.update { it.copy(error = null) }
                    }
                    is SseMessage.Reconnecting -> {
                        _uiState.update { it.copy(error = msg.error ?: "Reconnecting to services…") }
                    }
                    is SseMessage.Event -> {
                        if (msg.event.event == "health") {
                            val health = withContext(Dispatchers.Default) {
                                runCatching { api.json.decodeFromString<HealthResponse>(msg.event.data) }.getOrNull()
                            } ?: return@collect
                            _uiState.update { it.copy(health = health, error = null) }
                            cache.putAsync(CACHE_HEALTH, health)
                        }
                    }
                }
            }
        }
    }

    fun stopPolling() {
        pollingJob?.cancel()
        pollingJob = null
    }

    fun refresh() {
        if (_uiState.value.isRefreshing) return
        viewModelScope.launch {
            _uiState.update { it.copy(isRefreshing = true) }
            try {
                fetchHealth(includeCatCam = true)
            } finally {
                _uiState.update { it.copy(isRefreshing = false) }
            }
        }
    }

    fun selectFilter(group: ServiceGroup) {
        _uiState.update { it.copy(filter = group) }
    }

    private suspend fun fetchHealth(includeCatCam: Boolean) = coroutineScope {
        val healthDef = async { api.getJson<HealthResponse>("/pc/api/health", timeoutMs = 15_000L) }
        val catCamDef = if (includeCatCam) {
            async { api.getJson<CatCamState>("/pc/api/catcam").getOrNull() }
        } else {
            null
        }

        val healthRes = healthDef.await()
        val catCam = catCamDef?.await()

        if (catCam != null) {
            receivedCamState = true
            cache.putAsync(CACHE_CATCAM, catCam)
        }

        when (healthRes) {
            is ApiResult.Success -> {
                cache.putAsync(CACHE_HEALTH, healthRes.data)
                _uiState.update { cur ->
                    cur.copy(
                        health = healthRes.data,
                        error = null,
                        catCamEnabled = catCam?.enabled ?: cur.catCamEnabled,
                    )
                }
            }
            is ApiResult.Error -> {
                _uiState.update { cur ->
                    cur.copy(
                        error = healthRes.message,
                        catCamEnabled = catCam?.enabled ?: cur.catCamEnabled,
                    )
                }
            }
        }
    }

    override fun onCleared() {
        stopPolling()
        super.onCleared()
    }

    companion object {
        private const val CACHE_HEALTH = "health:report"
        private const val CACHE_CATCAM = "catcam:state"

        fun factory(api: PcApiClient, cache: LocalCache): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return ServicesViewModel(api, cache) as T
                }
            }
    }
}
