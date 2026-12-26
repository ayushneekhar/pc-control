package com.neekhar.pccontrol.feature.agent

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.neekhar.pccontrol.core.network.ApiResult
import com.neekhar.pccontrol.core.network.PcApiClient
import com.neekhar.pccontrol.core.network.SseMessage
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString

@Serializable
data class McpServerInfo(
    val name: String,
    val enabled: Boolean = true,
    val transport: String = "stdio",
    val summary: String = "",
    val toolCount: Int? = null,
    val tools: List<String> = emptyList(),
    val probing: Boolean = false,
)

@Serializable
data class McpServersResponse(
    val servers: List<McpServerInfo> = emptyList(),
    val enabledCount: Int = 0,
    val totalCount: Int = 0,
    val totalEnabledTools: Int = 0,
    val probing: Boolean = false,
)

@Serializable
data class McpToggleRequest(val name: String, val enabled: Boolean)

@Immutable
data class McpServersUiState(
    val data: McpServersResponse? = null,
    val loading: Boolean = false,
    val refreshing: Boolean = false,
    val error: String? = null,
    /** Optimistic switch values keyed by server name while a toggle is in flight. */
    val pending: Map<String, Boolean> = emptyMap(),
) {
    fun enabledOf(server: McpServerInfo): Boolean = pending[server.name] ?: server.enabled

    /** e.g. "2 / 4 enabled · 52 tools", reflecting optimistic toggles. */
    val summary: String?
        get() {
            val d = data ?: return null
            if (d.totalCount == 0) return "No servers configured"
            val enabled = d.servers.filter { enabledOf(it) }
            val tools = enabled.sumOf { it.toolCount ?: 0 }
            return "${enabled.size} / ${d.totalCount} enabled · $tools ${if (tools == 1) "tool" else "tools"}"
        }
}

class McpServersViewModel(private val api: PcApiClient) : ViewModel() {
    private val _uiState = MutableStateFlow(McpServersUiState())
    val uiState: StateFlow<McpServersUiState> = _uiState.asStateFlow()

    private var pollJob: Job? = null
    private var visible = false

    /** Load the list; silent when data is already shown (used by Settings for the row subtitle). */
    fun load() {
        visible = true
        viewModelScope.launch {
            if (_uiState.value.data == null) _uiState.update { it.copy(loading = true) }
            apply(api.getJson<McpServersResponse>("/pc/api/mcp"))
            _uiState.update { it.copy(loading = false) }
        }
    }

    /** Re-probe tool counts on the PC. */
    fun refresh() {
        if (_uiState.value.refreshing) return
        viewModelScope.launch {
            _uiState.update { it.copy(refreshing = true) }
            apply(api.postJson<McpServersResponse>("/pc/api/mcp/refresh"))
            _uiState.update { it.copy(refreshing = false) }
        }
    }

    fun toggle(name: String, enabled: Boolean) {
        if (name in _uiState.value.pending) return
        _uiState.update { it.copy(pending = it.pending + (name to enabled), error = null) }
        viewModelScope.launch {
            val res = api.postJson<McpToggleRequest, McpServersResponse>(
                pathOrUrl = "/pc/api/mcp/toggle",
                body = McpToggleRequest(name = name, enabled = enabled),
                timeoutMs = 45_000L,
            )
            when (res) {
                is ApiResult.Success -> _uiState.update {
                    it.copy(data = res.data, pending = it.pending - name, error = null)
                }
                is ApiResult.Error -> _uiState.update {
                    it.copy(
                        pending = it.pending - name,
                        error = "Couldn't turn $name ${if (enabled) "on" else "off"}: ${res.message}",
                    )
                }
            }
            if (res is ApiResult.Success) pollWhileProbing(res.data)
        }
    }

    fun dismissError() = _uiState.update { it.copy(error = null) }

    fun onPause() {
        visible = false
        pollJob?.cancel()
        pollJob = null
    }

    private fun apply(res: ApiResult<McpServersResponse>) {
        when (res) {
            is ApiResult.Success -> {
                _uiState.update { it.copy(data = res.data, error = null) }
                pollWhileProbing(res.data)
            }
            is ApiResult.Error -> _uiState.update { it.copy(error = res.message) }
        }
    }

    /** Subscribe to server-pushed `mcp_servers` SSE while background probes are running. */
    private fun pollWhileProbing(data: McpServersResponse) {
        if (!visible || !data.probing) {
            pollJob?.cancel()
            pollJob = null
            return
        }
        if (pollJob?.isActive == true) return
        pollJob = viewModelScope.launch {
            api.sseStatusFlow(
                url = "/pc/api/stream?topics=mcp_servers",
                initialRetryMs = 1_500L,
                maxRetryMs = 15_000L,
            ).catch { /* reconnects automatically */ }.collect { msg ->
                if (msg is SseMessage.Event && msg.event.event == "mcp_servers") {
                    val parsed = runCatching {
                        api.json.decodeFromString<McpServersResponse>(msg.event.data)
                    }.getOrNull() ?: return@collect
                    _uiState.update { it.copy(data = parsed, error = null) }
                    if (!parsed.probing) {
                        pollJob?.cancel()
                        pollJob = null
                    }
                }
            }
        }
    }

    override fun onCleared() {
        onPause()
        super.onCleared()
    }
}
