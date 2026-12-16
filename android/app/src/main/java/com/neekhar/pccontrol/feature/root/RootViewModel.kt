package com.neekhar.pccontrol.feature.root

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.neekhar.pccontrol.core.network.ApiResult
import com.neekhar.pccontrol.core.network.PcApiClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString

@Immutable
data class RootAlert(
    val title: String,
    val message: String,
    val requiresReenroll: Boolean = false,
)

enum class EnrollmentState(val label: String) {
    CHECKING("Checking enrollment…"),
    MISSING("Set up this phone"),
    PENDING("Waiting for laptop confirmation"),
    ENROLLED("Enrolled"),
    INVALID("Approval key invalidated"),
    REJECTED("Signature rejected"),
    UNKNOWN("Enrollment unavailable"),
}

@Immutable
data class RootUiState(
    val rootdState: RootdState = RootdState.UNKNOWN,
    val isLive: Boolean = false,
    val enrollment: EnrollmentState = EnrollmentState.CHECKING,
    val enrollmentBusy: Boolean = false,
    val enrollmentError: String? = null,
    val host: String = "",
    val deviceFingerprint: String? = null,
    val pending: List<RootRequest> = emptyList(),
    val recentlyResolved: List<RootRequest> = emptyList(),
    val history: List<RootRequest> = emptyList(),
    val historyError: String? = null,
    val isRefreshing: Boolean = false,
    val busyKey: String? = null,
    val selectedId: String? = null,
    val detailRequest: RootRequest? = null,
    val detailLoading: Boolean = false,
    val detailError: String? = null,
    val alert: RootAlert? = null,
) {
    val waitingCount: Int get() = pending.count { it.status == "pending" }

    val visiblePending: List<RootRequest>
        get() {
            if (recentlyResolved.isEmpty()) return pending
            val activeIds = pending.mapTo(HashSet()) { it.id }
            return (pending + recentlyResolved.filterNot { it.id in activeIds })
                .sortedByDescending { it.created }
        }
}

class RootViewModel(
    private val api: PcApiClient,
    private val signer: RootSignerBridge,
    autoLoad: Boolean = true,
) : ViewModel() {

    private val _uiState = MutableStateFlow(RootUiState())
    val uiState: StateFlow<RootUiState> = _uiState.asStateFlow()

    val waitingCount: StateFlow<Int> = _uiState
        .map { it.waitingCount }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    private val enrollmentMutex = Mutex()
    private var pendingUntilMs = 0L
    private var invalidFingerprint: String? = null
    private var signatureRejected = false
    private var sseJob: Job? = null
    private var fallbackPollJob: Job? = null
    private val resolvedHoldJobs = mutableMapOf<String, Job>()
    private var appForeground: Boolean = false
    private var screenVisible: Boolean = false

    init {
        if (autoLoad) {
            viewModelScope.launch {
                refreshEnrollmentStateAsync()
            }
        }
    }

    fun setAppForeground(foreground: Boolean) {
        if (appForeground == foreground) return
        appForeground = foreground
        if (foreground) {
            startEventsStream()
            reconcileFallbackPoll()
        } else {
            stopEventsStream()
            stopFallbackPoll()
        }
    }

    fun setScreenVisible(visible: Boolean) {
        if (screenVisible == visible) return
        screenVisible = visible
        if (visible) {
            viewModelScope.launch {
                launch { refreshEnrollmentStateAsync() }
                if (!_uiState.value.isLive) {
                    fetchPending()
                }
                if (_uiState.value.rootdState == RootdState.OK) {
                    fetchHistory()
                }
            }
            reconcileFallbackPoll()
        } else {
            stopFallbackPoll()
        }
    }

    fun startPolling() {
        setAppForeground(true)
    }

    fun stopPolling() {
        appForeground = false
        screenVisible = false
        stopEventsStream()
        stopFallbackPoll()
    }

    private fun startEventsStream() {
        if (sseJob?.isActive == true) return
        sseJob = viewModelScope.launch {
            api.sseFlow("/pc/api/events")
                .catch {
                    _uiState.update { it.copy(isLive = false) }
                    reconcileFallbackPoll()
                }
                .collect { event ->
                    when (event.event) {
                        "hello" -> {
                            val payload = runCatching {
                                api.json.decodeFromString<RootSseHello>(event.data)
                            }.getOrNull() ?: return@collect
                            val nextState = RootdState.fromWire(payload.rootd)
                            val sorted = payload.pending
                                .filter { it.status == "pending" || it.status == "running" }
                                .sortedByDescending { it.created }
                            _uiState.update {
                                it.copy(
                                    rootdState = nextState,
                                    isLive = true,
                                    pending = sorted,
                                )
                            }
                            stopFallbackPoll()
                            if (screenVisible && nextState == RootdState.OK) {
                                launch { fetchHistory() }
                            }
                        }
                        "rootd" -> {
                            val payload = runCatching {
                                api.json.decodeFromString<RootSseRootd>(event.data)
                            }.getOrNull() ?: return@collect
                            val nextState = RootdState.fromWire(payload.state)
                            _uiState.update { cur ->
                                val nextPending = when {
                                    payload.pending != null -> payload.pending
                                        .filter { it.status == "pending" || it.status == "running" }
                                        .sortedByDescending { it.created }
                                    nextState != RootdState.OK -> emptyList()
                                    else -> cur.pending
                                }
                                cur.copy(
                                    rootdState = nextState,
                                    isLive = true,
                                    pending = nextPending,
                                )
                            }
                            if (screenVisible && nextState == RootdState.OK) {
                                launch { fetchHistory() }
                            }
                        }
                        "request", "update" -> {
                            val req = runCatching {
                                api.json.decodeFromString<RootRequest>(event.data)
                            }.getOrNull() ?: return@collect
                            upsertPendingFromSse(req)
                            if (screenVisible && req.status != "pending" && req.status != "running") {
                                launch { fetchHistory() }
                            }
                        }
                        "enrolled" -> {
                            launch { refreshEnrollmentStateAsync() }
                        }
                        "ping" -> {
                            if (!_uiState.value.isLive) {
                                _uiState.update { it.copy(isLive = true) }
                                stopFallbackPoll()
                            }
                        }
                    }
                }
        }
    }

    private fun stopEventsStream() {
        sseJob?.cancel()
        sseJob = null
        _uiState.update { it.copy(isLive = false) }
    }

    private fun reconcileFallbackPoll() {
        if (!appForeground || !screenVisible || _uiState.value.isLive) {
            stopFallbackPoll()
            return
        }
        if (fallbackPollJob?.isActive == true) return
        fallbackPollJob = viewModelScope.launch {
            while (isActive && appForeground && screenVisible && !_uiState.value.isLive) {
                delay(FALLBACK_POLL_INTERVAL_MS)
                if (!appForeground || !screenVisible || _uiState.value.isLive) break
                fetchPending()
                if (_uiState.value.rootdState == RootdState.OK) {
                    fetchHistory()
                }
            }
        }
    }

    private fun stopFallbackPoll() {
        fallbackPollJob?.cancel()
        fallbackPollJob = null
    }

    private fun upsertPendingFromSse(req: RootRequest) {
        val wasDisplayedPending = _uiState.value.pending.any { it.id == req.id && it.status == "pending" }
        _uiState.update { state ->
            val without = state.pending.filterNot { it.id == req.id }
            val nextPending = if (req.status == "pending" || req.status == "running") {
                (without + req).sortedByDescending { it.created }
            } else {
                without
            }
            val nextDetail = if (state.selectedId == req.id) req else state.detailRequest
            state.copy(
                rootdState = RootdState.OK,
                isLive = true,
                pending = nextPending,
                detailRequest = nextDetail,
            )
        }
        if (screenVisible && wasDisplayedPending && (req.status == "denied" || req.status == "done")) {
            holdResolvedBriefly(req)
        }
    }

    fun refresh() {
        viewModelScope.launch {
            _uiState.update { it.copy(isRefreshing = true) }
            try {
                launch { refreshEnrollmentStateAsync() }
                fetchPending()
                if (_uiState.value.rootdState == RootdState.OK) {
                    fetchHistory()
                }
            } finally {
                _uiState.update { it.copy(isRefreshing = false) }
            }
        }
    }

    fun refreshEnrollmentState() {
        viewModelScope.launch {
            refreshEnrollmentStateAsync()
        }
    }

    fun requestEnrollment() {
        if (_uiState.value.enrollmentBusy) return
        viewModelScope.launch { refreshEnrollmentStateAsync(submit = true) }
    }

    private suspend fun refreshEnrollmentStateAsync(submit: Boolean = false) = enrollmentMutex.withLock {
        val host = runCatching { java.net.URI(api.apiBaseUrl).host }.getOrNull().orEmpty()
        if (_uiState.value.host != host) {
            pendingUntilMs = 0L
            signatureRejected = false
        }
        _uiState.update { it.copy(enrollmentBusy = true, enrollmentError = null, host = host) }
        try {
            val key = if (submit) withContext(Dispatchers.IO) {
                val replace = invalidFingerprint != null && invalidFingerprint == signer.deviceFingerprint()
                signer.enrollmentKey(replaceInvalid = replace)
            } else null
            val fp = key?.fingerprint ?: withContext(Dispatchers.IO) { signer.deviceFingerprint() }
            _uiState.update { it.copy(deviceFingerprint = fp) }
            val next = when {
                fp.isNullOrBlank() -> EnrollmentState.MISSING
                fp == invalidFingerprint -> EnrollmentState.INVALID
                else -> {
                    val response = if (key != null) {
                        api.postJson<EnrollmentRequest, EnrollmentResponse>(
                            "/pc/api/enroll", EnrollmentRequest(android.os.Build.MODEL, key.pem),
                        )
                    } else {
                        api.getJson<EnrollmentResponse>("/pc/api/enroll/status?fingerprint=$fp")
                    }
                    when (response) {
                        is ApiResult.Error -> error(response.message)
                        is ApiResult.Success -> {
                            if (key != null) {
                                check(response.data.fingerprint == fp) { "Laptop returned a different fingerprint." }
                                pendingUntilMs = System.currentTimeMillis() + 15 * 60_000L
                                signatureRejected = false
                            }
                            if (response.data.enrolled) pendingUntilMs = 0L
                            when {
                                signatureRejected -> EnrollmentState.REJECTED
                                response.data.enrolled -> EnrollmentState.ENROLLED
                                System.currentTimeMillis() < pendingUntilMs -> EnrollmentState.PENDING
                                else -> EnrollmentState.MISSING
                            }
                        }
                    }
                }
            }
            _uiState.update { it.copy(enrollment = next) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _uiState.update { it.copy(enrollment = EnrollmentState.UNKNOWN, enrollmentError = e.message ?: "Check connection") }
        } finally {
            _uiState.update { it.copy(enrollmentBusy = false) }
        }
    }

    private suspend fun fetchPending() {
        when (val res = api.getJson<RootPendingResponse>("/pc/api/root/pending")) {
            is ApiResult.Success -> {
                val sorted = res.data.requests
                    .filter { it.status == "pending" || it.status == "running" }
                    .sortedByDescending { it.created }
                _uiState.update {
                    it.copy(
                        rootdState = RootdState.OK,
                        isLive = true,
                        pending = sorted,
                    )
                }
            }
            is ApiResult.Error -> {
                val nextState = when {
                    res.statusCode == 503 && res.message.contains("not_installed", ignoreCase = true) ->
                        RootdState.NOT_INSTALLED
                    res.statusCode == 503 -> RootdState.DOWN
                    else -> _uiState.value.rootdState
                }
                _uiState.update {
                    it.copy(
                        rootdState = nextState,
                        isLive = false,
                        pending = if (res.statusCode == 503) emptyList() else it.pending,
                    )
                }
            }
        }
    }

    private suspend fun fetchHistory() {
        when (val res = api.getJson<RootHistoryResponse>("/pc/api/root/history?limit=60")) {
            is ApiResult.Success -> {
                _uiState.update { it.copy(history = res.data.history, historyError = null) }
            }
            is ApiResult.Error -> {
                _uiState.update { it.copy(historyError = res.message) }
            }
        }
    }

    fun openDetail(id: String) {
        _uiState.update {
            val cached = it.pending.find { r -> r.id == id } ?: it.history.find { r -> r.id == id }
            it.copy(
                selectedId = id,
                detailRequest = cached,
                detailLoading = cached == null,
                detailError = null,
            )
        }
        viewModelScope.launch {
            when (val res = api.getJson<RootRequestDetailResponse>("/pc/api/root/request/$id")) {
                is ApiResult.Success -> {
                    _uiState.update { state ->
                        if (state.selectedId == id) {
                            state.copy(
                                detailRequest = res.data.request,
                                detailLoading = false,
                                detailError = null,
                            )
                        } else {
                            state
                        }
                    }
                }
                is ApiResult.Error -> {
                    _uiState.update { state ->
                        if (state.selectedId == id) {
                            state.copy(detailLoading = false, detailError = res.message)
                        } else {
                            state
                        }
                    }
                }
            }
        }
    }

    fun closeDetail() {
        _uiState.update {
            it.copy(selectedId = null, detailRequest = null, detailLoading = false, detailError = null)
        }
    }

    fun dismissAlert() {
        _uiState.update { it.copy(alert = null) }
    }

    fun decide(req: RootRequest, decision: Decision) {
        if (_uiState.value.busyKey != null) return
        val fp = signer.deviceFingerprint()
        if (fp.isNullOrBlank() || !signer.hasKey()) {
            _uiState.update {
                it.copy(
                    alert = RootAlert(
                        title = if (decision == Decision.APPROVE) "Not approved" else "Not denied",
                        message = "This phone isn't set up for root approvals yet. Open Settings > Root approvals.",
                        requiresReenroll = true,
                    ),
                )
            }
            return
        }
        if ((req.expires * 1000.0).toLong() <= System.currentTimeMillis()) {
            _uiState.update {
                it.copy(
                    alert = RootAlert(
                        title = if (decision == Decision.APPROVE) "Not approved" else "Not denied",
                        message = "This request already expired.",
                    ),
                )
            }
            return
        }
        if (!RootPayload.argvLooksSafe(req.argv)) {
            _uiState.update {
                it.copy(
                    alert = RootAlert(
                        title = "Refused to sign",
                        message = "argv contains characters that cannot be shown faithfully.",
                    ),
                )
            }
            return
        }

        val key = "${req.id}:${decision.wireValue}"
        _uiState.update { it.copy(busyKey = key) }
        viewModelScope.launch {
            try {
                when (val signed = signer.signDecision(decision, req)) {
                    is SignOutcome.Cancelled -> Unit
                    is SignOutcome.Error -> {
                        if (signed.requiresReenroll) {
                            invalidFingerprint = fp
                            _uiState.update { it.copy(enrollment = EnrollmentState.INVALID) }
                        }
                        _uiState.update {
                            it.copy(
                                alert = RootAlert(
                                    title = if (decision == Decision.APPROVE) "Not approved" else "Not denied",
                                    message = signed.message,
                                    requiresReenroll = signed.requiresReenroll,
                                ),
                            )
                        }
                    }
                    is SignOutcome.Signed -> {
                        val payload = RootDecideRequest(
                            id = req.id,
                            device = fp,
                            signature = signed.signatureBase64,
                        )
                        when (val res = api.postJson<RootDecideRequest, RootDecideResponse>(
                            "/pc/api/root/${decision.wireValue}",
                            payload,
                        )) {
                            is ApiResult.Success -> {
                                signatureRejected = false
                                _uiState.update { it.copy(enrollment = EnrollmentState.ENROLLED) }
                                val updated = res.data.request
                                if (updated != null) {
                                    applyRequestUpdate(updated)
                                }
                                fetchPending()
                                fetchHistory()
                            }
                            is ApiResult.Error -> {
                                val reenroll = res.statusCode == 403
                                val msg = if (reenroll) {
                                    signatureRejected = true
                                    _uiState.update { it.copy(enrollment = EnrollmentState.REJECTED) }
                                    "The laptop rejected this signature. Check this phone’s enrollment."
                                } else {
                                    res.message
                                }
                                _uiState.update {
                                    it.copy(
                                        alert = RootAlert(
                                            title = if (decision == Decision.APPROVE) "Not approved" else "Not denied",
                                            message = msg,
                                            requiresReenroll = reenroll,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }
            } finally {
                _uiState.update { it.copy(busyKey = null) }
            }
        }
    }

    private fun applyRequestUpdate(updated: RootRequest) {
        _uiState.update { state ->
            val nextPending = state.pending
                .map { if (it.id == updated.id) updated else it }
                .filter { it.status == "pending" || it.status == "running" }
            val nextDetail = if (state.selectedId == updated.id) updated else state.detailRequest
            state.copy(pending = nextPending, detailRequest = nextDetail)
        }
        if (updated.status == "denied" || updated.status == "done") {
            holdResolvedBriefly(updated)
        }
    }

    private fun holdResolvedBriefly(resolved: RootRequest) {
        _uiState.update { state ->
            val next = state.recentlyResolved.filterNot { it.id == resolved.id } + resolved
            state.copy(recentlyResolved = next)
        }
        resolvedHoldJobs.remove(resolved.id)?.cancel()
        resolvedHoldJobs[resolved.id] = viewModelScope.launch {
            delay(RESOLVED_MORPH_HOLD_MS)
            _uiState.update { state ->
                state.copy(recentlyResolved = state.recentlyResolved.filterNot { it.id == resolved.id })
            }
            resolvedHoldJobs.remove(resolved.id)
        }
    }

    override fun onCleared() {
        resolvedHoldJobs.values.forEach { it.cancel() }
        resolvedHoldJobs.clear()
        stopPolling()
        super.onCleared()
    }

    companion object {
        private const val FALLBACK_POLL_INTERVAL_MS = 30_000L
        private const val RESOLVED_MORPH_HOLD_MS = 1_150L
    }
}
