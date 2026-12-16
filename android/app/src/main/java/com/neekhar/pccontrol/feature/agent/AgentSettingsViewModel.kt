package com.neekhar.pccontrol.feature.agent

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.neekhar.pccontrol.core.network.ApiResult
import com.neekhar.pccontrol.core.network.PcApiClient
import com.neekhar.pccontrol.core.network.SseMessage
import com.neekhar.pccontrol.core.storage.AppPrefs
import com.neekhar.pccontrol.core.storage.ChatBusySendMode
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.decodeFromString

data class AgentSettingsUiState(
    val agentState: AgentState? = null,
    val pendingEngine: String? = null,
    val agentError: String? = null,
    val usage: AgentUsageResponse? = null,
    val usageLoading: Boolean = true,
    val usageUpdating: Boolean = false,
    val usageError: String? = null,
    val settings: AgentSettings? = null,
    val settingsError: String? = null,
    val saving: Boolean = false,
    val restartingClaude: Boolean = false,
    val resetting: Boolean = false,
    val noticeMessage: String? = null,
    val isRefreshing: Boolean = false,
    val busySendMode: ChatBusySendMode = ChatBusySendMode.QUEUE,
) {
    val selectedEngine: String
        get() = pendingEngine ?: agentState?.engine ?: "claude"

    val isSwitching: Boolean
        get() = pendingEngine != null || agentState?.switching == true

    val isUnavailable: Boolean
        get() = agentState != null && !agentState.available

    val isSelectedActive: Boolean
        get() = agentState?.let {
            when (selectedEngine) {
                "claude" -> it.claudeActive
                "kiro" -> it.kiroActive
                "codex" -> it.codexActive
                else -> it.geminiActive
            }
        } ?: false
}

class AgentSettingsViewModel(
    private val api: PcApiClient,
    autoLoad: Boolean = true,
    private val prefs: AppPrefs? = null,
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        AgentSettingsUiState(
            busySendMode = prefs?.current?.value?.chatBusySendMode ?: ChatBusySendMode.QUEUE,
        ),
    )
    val uiState: StateFlow<AgentSettingsUiState> = _uiState.asStateFlow()

    private var refreshJob: Job? = null
    private var refreshSeq = 0L
    private var usageJob: Job? = null
    private var usageSeq = 0L
    private var sseJob: Job? = null
    private var switchTimeoutJob: Job? = null

    init {
        prefs?.let { appPrefs ->
            viewModelScope.launch {
                appPrefs.chatBusySendMode.collect { mode ->
                    _uiState.update { state ->
                        if (state.busySendMode == mode) state else state.copy(busySendMode = mode)
                    }
                }
            }
        }
        if (autoLoad) {
            refreshInternal(forceUsage = false, showPullIndicator = false)
        }
    }

    fun setBusySendMode(mode: ChatBusySendMode) {
        if (_uiState.value.busySendMode == mode) return
        _uiState.update { it.copy(busySendMode = mode) }
        prefs?.let { appPrefs ->
            viewModelScope.launch {
                appPrefs.setChatBusySendMode(mode)
            }
        }
    }

    fun onScreenResume() {
        startEventStream()
        if (refreshJob?.isActive == true) return
        refreshInternal(forceUsage = false, showPullIndicator = false)
    }

    fun onScreenPause() {
        sseJob?.cancel()
        sseJob = null
    }

    private fun startEventStream() {
        if (sseJob?.isActive == true) return
        sseJob = viewModelScope.launch {
            api.sseStatusFlow(
                url = "/pc/api/stream?topics=usage,agent",
                initialRetryMs = 1_500L,
                maxRetryMs = 20_000L,
            ).catch { /* reconnects automatically */ }.collect { msg ->
                if (msg !is SseMessage.Event) return@collect
                when (msg.event.event) {
                    "usage" -> {
                        val parsed = runCatching {
                            api.json.decodeFromString<AgentUsageResponse>(msg.event.data)
                        }.getOrNull() ?: return@collect
                        val isStillUpdating = parsed.stale == true || parsed.refreshing == true
                        _uiState.update {
                            it.copy(
                                usage = parsed,
                                usageLoading = false,
                                usageUpdating = isStillUpdating,
                                usageError = null,
                            )
                        }
                        if (!isStillUpdating) {
                            viewModelScope.launch { loadSettingsSuspend() }
                        }
                    }
                    "agent" -> {
                        val next = runCatching {
                            api.json.decodeFromString<AgentState>(msg.event.data)
                        }.getOrNull() ?: return@collect
                        applyIncomingAgentState(next)
                    }
                }
            }
        }
    }

    private fun isEngineActiveInState(state: AgentState, target: String): Boolean = when (target) {
        "claude" -> state.claudeActive
        "kiro" -> state.kiroActive
        "codex" -> state.codexActive
        else -> state.geminiActive
    }

    private fun applyIncomingAgentState(next: AgentState) {
        val pending = _uiState.value.pendingEngine
        if (pending != null) {
            if (!next.available) {
                switchTimeoutJob?.cancel()
                switchTimeoutJob = null
                _uiState.update {
                    it.copy(agentState = next, pendingEngine = null, agentError = "Agent switch not installed")
                }
                return
            }
            if (isEngineActiveInState(next, pending)) {
                switchTimeoutJob?.cancel()
                switchTimeoutJob = null
                _uiState.update {
                    it.copy(agentState = next, pendingEngine = null, agentError = null)
                }
                return
            }
        }
        _uiState.update { it.copy(agentState = next, agentError = null) }
    }

    fun refreshAll(forceUsage: Boolean = true) {
        refreshInternal(forceUsage = forceUsage, showPullIndicator = true)
    }

    private fun refreshInternal(forceUsage: Boolean, showPullIndicator: Boolean) {
        val seq = ++refreshSeq
        refreshJob?.cancel()
        if (showPullIndicator) {
            _uiState.update { it.copy(isRefreshing = true) }
        }
        val startedAtMs = System.currentTimeMillis()
        refreshJob = viewModelScope.launch {
            try {
                val activeUsageJob = startUsageRefresh(force = forceUsage, silent = false)
                withTimeoutOrNull(PULL_REFRESH_HARD_CAP_MS) {
                    coroutineScope {
                        launch { loadAgentStateSuspend() }
                        launch { loadSettingsSuspend() }
                        launch {
                            val waitMs = if (_uiState.value.usage != null) {
                                PULL_USAGE_WAIT_MS
                            } else {
                                PULL_USAGE_INITIAL_WAIT_MS
                            }
                            withTimeoutOrNull(waitMs) { activeUsageJob.join() }
                        }
                    }
                }
                if (showPullIndicator) {
                    val elapsed = System.currentTimeMillis() - startedAtMs
                    if (elapsed < MIN_PULL_INDICATOR_MS) {
                        delay(MIN_PULL_INDICATOR_MS - elapsed)
                    }
                }
            } finally {
                if (refreshSeq == seq) {
                    _uiState.update { it.copy(isRefreshing = false) }
                }
            }
        }
    }

    fun loadAgentState() {
        viewModelScope.launch { loadAgentStateSuspend() }
    }

    private suspend fun loadAgentStateSuspend() {
        if (_uiState.value.pendingEngine != null) return
        when (val res = api.getJson<AgentState>("/pc/api/agent")) {
            is ApiResult.Success -> {
                if (_uiState.value.pendingEngine == null) {
                    _uiState.update { it.copy(agentState = res.data, agentError = null) }
                }
            }
            is ApiResult.Error -> {
                if (_uiState.value.pendingEngine == null) {
                    _uiState.update { it.copy(agentError = res.message) }
                }
            }
        }
    }

    fun loadSettings() {
        viewModelScope.launch { loadSettingsSuspend() }
    }

    private suspend fun loadSettingsSuspend() {
        when (val res = api.getJson<AgentSettings>("/pc/api/agent/settings")) {
            is ApiResult.Success -> _uiState.update { it.copy(settings = res.data, settingsError = null) }
            is ApiResult.Error -> _uiState.update { it.copy(settingsError = res.message) }
        }
    }

    fun loadUsage(force: Boolean = false, silent: Boolean = false) {
        startUsageRefresh(force = force, silent = silent)
    }

    private fun startUsageRefresh(force: Boolean, silent: Boolean): Job {
        val seq = ++usageSeq
        usageJob?.cancel()
        if (!silent) {
            val hasUsage = _uiState.value.usage != null
            _uiState.update {
                it.copy(
                    usageLoading = !hasUsage,
                    usageUpdating = hasUsage || force,
                )
            }
        }
        val job = viewModelScope.launch {
            try {
                val path = if (force) "/pc/api/agent/usage?refresh=1" else "/pc/api/agent/usage"
                when (val res = api.getJson<AgentUsageResponse>(path, timeoutMs = USAGE_TIMEOUT_MS)) {
                    is ApiResult.Success -> {
                        if (usageSeq != seq) return@launch
                        val isStillUpdating = res.data.stale == true || res.data.refreshing == true
                        _uiState.update {
                            it.copy(
                                usage = res.data,
                                usageLoading = false,
                                usageUpdating = isStillUpdating,
                                usageError = null,
                            )
                        }
                        // Reload settings asynchronously so newly discovered emails appear in pickers
                        // without blocking usage completion. Live completion pushes over `usage` SSE.
                        viewModelScope.launch { loadSettingsSuspend() }
                        if (isStillUpdating) {
                            startEventStream()
                        }
                    }
                    is ApiResult.Error -> {
                        if (usageSeq != seq) return@launch
                        _uiState.update {
                            it.copy(usageLoading = false, usageUpdating = false, usageError = res.message)
                        }
                    }
                }
            } finally {
                if (usageSeq == seq) {
                    _uiState.update { state ->
                        if (state.usageLoading) state.copy(usageLoading = false) else state
                    }
                }
            }
        }
        usageJob = job
        return job
    }

    fun selectEngine(target: String) {
        val cur = _uiState.value.agentState ?: return
        if (!cur.available || _uiState.value.pendingEngine != null || cur.switching) return
        if (target == cur.engine && isEngineActiveInState(cur, target)) return

        switchTimeoutJob?.cancel()
        startEventStream()
        _uiState.update { it.copy(pendingEngine = target, agentError = null) }
        switchTimeoutJob = viewModelScope.launch {
            when (val postRes = api.postJson<SetAgentEngineRequest, AgentState>("/pc/api/agent", SetAgentEngineRequest(target))) {
                is ApiResult.Error -> {
                    _uiState.update {
                        it.copy(pendingEngine = null, agentError = postRes.message)
                    }
                    return@launch
                }
                is ApiResult.Success -> {
                    applyIncomingAgentState(postRes.data)
                    if (_uiState.value.pendingEngine == null) return@launch
                }
            }

            // Wait for server-pushed `agent` SSE state transition instead of 2s REST polling.
            delay(AGENT_SWITCH_TIMEOUT_MS)
            if (_uiState.value.pendingEngine == target) {
                // Single final reconciliation check before declaring timeout
                val finalRes = api.getJson<AgentState>("/pc/api/agent")
                if (finalRes is ApiResult.Success) {
                    applyIncomingAgentState(finalRes.data)
                    if (_uiState.value.pendingEngine == null) return@launch
                }
                val label = when (target) {
                    "claude" -> "Claude"
                    "kiro" -> "Kiro"
                    "codex" -> "Codex"
                    else -> "Gemini"
                }
                _uiState.update {
                    it.copy(pendingEngine = null, agentError = "Switch to $label timed out")
                }
            }
        }
    }

    fun updateSettings(patch: AgentSettingsPatch) {
        if (_uiState.value.saving) return
        _uiState.update { it.copy(saving = true, settingsError = null) }
        viewModelScope.launch {
            when (val res = api.postJson<AgentSettingsPatch, AgentSettings>("/pc/api/agent/settings", patch)) {
                is ApiResult.Success -> _uiState.update {
                    it.copy(settings = res.data, saving = false, settingsError = null)
                }
                is ApiResult.Error -> _uiState.update {
                    it.copy(saving = false, settingsError = res.message)
                }
            }
        }
    }

    fun restartClaudeAgent() {
        if (_uiState.value.restartingClaude) return
        _uiState.update { it.copy(restartingClaude = true) }
        viewModelScope.launch {
            when (val res = api.postJson<Map<String, String>, Map<String, String>>(
                "/pc/api/services/pc-agent.service/restart",
                emptyMap(),
            )) {
                is ApiResult.Success -> {
                    // Service restart completes synchronously and D-Bus pushes `agent` state over SSE.
                    _uiState.update { it.copy(restartingClaude = false, noticeMessage = "Claude agent restarted.") }
                }
                is ApiResult.Error -> {
                    _uiState.update { it.copy(restartingClaude = false, settingsError = "Restart failed: ${res.message}") }
                }
            }
        }
    }

    fun resetConversation() {
        if (_uiState.value.resetting) return
        _uiState.update { it.copy(resetting = true) }
        viewModelScope.launch {
            when (val res = api.postJson<Map<String, String>, ResetAgentResponse>("/pc/api/agent/reset", emptyMap())) {
                is ApiResult.Success -> {
                    val msg = res.data.message.ifBlank { "Next message will start fresh." }
                    _uiState.update { it.copy(resetting = false, noticeMessage = msg) }
                }
                is ApiResult.Error -> {
                    _uiState.update { it.copy(resetting = false, settingsError = "Reset failed: ${res.message}") }
                }
            }
        }
    }

    fun dismissNotice() {
        _uiState.update { it.copy(noticeMessage = null) }
    }

    override fun onCleared() {
        refreshJob?.cancel()
        usageJob?.cancel()
        sseJob?.cancel()
        switchTimeoutJob?.cancel()
        super.onCleared()
    }

    companion object {
        private const val AGENT_SWITCH_TIMEOUT_MS = 30_000L
        private const val USAGE_TIMEOUT_MS = 20_000L
        private const val PULL_USAGE_WAIT_MS = 2_500L
        private const val PULL_USAGE_INITIAL_WAIT_MS = 6_000L
        private const val PULL_REFRESH_HARD_CAP_MS = 10_000L
        private const val MIN_PULL_INDICATOR_MS = 150L
    }
}
