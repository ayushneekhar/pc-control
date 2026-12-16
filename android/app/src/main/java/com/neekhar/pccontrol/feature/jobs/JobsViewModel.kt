package com.neekhar.pccontrol.feature.jobs

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.neekhar.pccontrol.core.network.ApiResult
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

/** Short-lived feedback line (rendered as a floating pill / inline in the detail). */
@Immutable
data class JobsToast(
    val message: String,
    val isError: Boolean = false,
    val nonce: Long = System.nanoTime(),
)

/** A ready-to-open tailored PDF; the screen turns this into ACTION_VIEW / ACTION_SEND. */
data class JobsPdfEvent(
    val file: File,
    val share: Boolean,
)

/** Busy keys for the detail action row. */
object JobsBusy {
    const val TAILOR = "tailor"
    const val PDF_OPEN = "pdf_open"
    const val PDF_SHARE = "pdf_share"
    const val BLOCK = "block"
    fun status(status: JobStatus): String = "status:${status.wire}"
}

@Immutable
data class JobsUiState(
    val filters: JobsFilters = JobsFilters(),
    val jobs: List<JobSummary> = emptyList(),
    val total: Int? = null,
    val stats: JobsStats? = null,
    val poll: JobsPollState? = null,
    val loaded: Boolean = false,
    val isRefreshing: Boolean = false,
    val listError: String? = null,
    val unavailable: Boolean = false,
    val pollRequesting: Boolean = false,
    val selectedId: Long? = null,
    val detail: JobDetail? = null,
    val detailLoading: Boolean = false,
    val detailError: String? = null,
    val busyAction: String? = null,
    val toast: JobsToast? = null,
) {
    val isPolling: Boolean get() = pollRequesting || poll?.isRunning == true

    /** Selected job: full detail when loaded, else the list row as an instant seed. */
    val selectedSummary: JobSummary?
        get() {
            val id = selectedId ?: return null
            return detail?.summary?.takeIf { it.id == id } ?: jobs.firstOrNull { it.id == id }
        }

    val selectedDetail: JobDetail?
        get() = detail?.takeIf { it.summary.id == selectedId }
}

class JobsViewModel(
    private val repository: JobsRepository,
) : ViewModel() {

    private val _uiState = MutableStateFlow(JobsUiState())
    val uiState: StateFlow<JobsUiState> = _uiState.asStateFlow()

    private val _pdfEvents = MutableSharedFlow<JobsPdfEvent>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val pdfEvents: SharedFlow<JobsPdfEvent> = _pdfEvents.asSharedFlow()

    private var sseJob: Job? = null
    private var listJob: Job? = null
    private var detailJob: Job? = null
    private var debounceJob: Job? = null
    private var pollWatchJob: Job? = null
    private var pendingDetailRefresh = false

    fun onResume() {
        startStream()
        refresh(userInitiated = false)
    }

    fun onPause() {
        sseJob?.cancel()
        sseJob = null
        pollWatchJob?.cancel()
        pollWatchJob = null
        debounceJob?.cancel()
        debounceJob = null
    }

    fun refresh(userInitiated: Boolean = true) {
        listJob?.cancel()
        listJob = viewModelScope.launch {
            if (userInitiated) _uiState.update { it.copy(isRefreshing = true) }
            try {
                loadListAndStats()
                if (userInitiated) _uiState.value.selectedId?.let { reloadDetail(it, showSpinner = false) }
            } finally {
                _uiState.update { it.copy(isRefreshing = false) }
            }
        }
    }

    fun toggleCompAligned() = updateFilters { it.copy(compAligned = !it.compAligned) }
    fun toggleRemote() = updateFilters { it.copy(remote = !it.remote) }
    fun toggleBengaluru() = updateFilters { it.copy(bengaluru = !it.bengaluru) }
    fun toggleSaved() = updateFilters { it.copy(saved = !it.saved) }
    fun toggleApplied() = updateFilters { it.copy(applied = !it.applied) }

    private fun updateFilters(transform: (JobsFilters) -> JobsFilters) {
        _uiState.update { it.copy(filters = transform(it.filters)) }
        refresh(userInitiated = false)
    }

    fun select(jobId: Long) {
        if (_uiState.value.selectedId == jobId && _uiState.value.selectedDetail != null) return
        _uiState.update {
            it.copy(
                selectedId = jobId,
                detailError = null,
                busyAction = null,
            )
        }
        reloadDetail(jobId, showSpinner = true)
    }

    /** Moves the selection by [delta] rows (j/k on DeX). */
    fun selectRelative(delta: Int) {
        val state = _uiState.value
        val jobs = state.jobs
        if (jobs.isEmpty()) return
        val current = jobs.indexOfFirst { it.id == state.selectedId }
        val next = if (current < 0) 0 else (current + delta).coerceIn(0, jobs.lastIndex)
        select(jobs[next].id)
    }

    fun closeDetail() {
        detailJob?.cancel()
        _uiState.update {
            it.copy(selectedId = null, detail = null, detailLoading = false, detailError = null, busyAction = null)
        }
    }

    fun dismissToast() {
        _uiState.update { it.copy(toast = null) }
    }

    fun setStatus(job: JobSummary, status: JobStatus, advanceAfterSkip: Boolean = false) {
        if (_uiState.value.busyAction != null) return
        if (job.jobStatus == status) return
        viewModelScope.launch {
            _uiState.update { it.copy(busyAction = JobsBusy.status(status)) }
            when (val res = repository.setStatus(job.id, status)) {
                is ApiResult.Success -> {
                    val updated = res.data.job ?: job.copy(status = res.data.status ?: status.wire)
                    val nextId = if (status == JobStatus.Skipped && advanceAfterSkip) neighbourOf(job.id) else null
                    _uiState.update { cur ->
                        cur.copy(
                            jobs = cur.jobs.map { if (it.id == updated.id) updated else it },
                            detail = cur.detail?.let { d ->
                                if (d.summary.id == updated.id) d.copy(summary = updated) else d
                            },
                            busyAction = null,
                            toast = JobsToast(
                                if (status == JobStatus.Skipped) "Skipped ${job.displayCompany}" else "Marked ${status.label.lowercase()}",
                            ),
                        )
                    }
                    if (status == JobStatus.Skipped) {
                        if (nextId != null) select(nextId) else closeDetail()
                    }
                    scheduleRefresh(includeDetail = false)
                }
                is ApiResult.Error -> {
                    _uiState.update { it.copy(busyAction = null, toast = JobsToast(res.message, isError = true)) }
                }
            }
        }
    }

    fun blockCompany(job: JobSummary) {
        val domain = job.companyDomain?.trim()?.takeIf { it.isNotEmpty() }
        if (domain == null) {
            _uiState.update { it.copy(toast = JobsToast("This job has no company domain", isError = true)) }
            return
        }
        if (_uiState.value.busyAction != null) return
        viewModelScope.launch {
            _uiState.update { it.copy(busyAction = JobsBusy.BLOCK) }
            when (val res = repository.blockCompany(domain)) {
                is ApiResult.Success -> {
                    val skipped = res.data.skippedJobs ?: 0
                    _uiState.update {
                        it.copy(
                            busyAction = null,
                            jobs = it.jobs.filterNot { j -> j.companyDomain.equals(domain, ignoreCase = true) },
                            toast = JobsToast(
                                "Blocked ${job.displayCompany}" +
                                    if (skipped > 0) " · $skipped ${if (skipped == 1) "job" else "jobs"} skipped" else "",
                            ),
                        )
                    }
                    closeDetail()
                    scheduleRefresh(includeDetail = false)
                }
                is ApiResult.Error -> {
                    _uiState.update { it.copy(busyAction = null, toast = JobsToast(res.message, isError = true)) }
                }
            }
        }
    }

    /** POST tailor (slow), then download the new PDF and ask the screen to open it. */
    fun tailorPdf(job: JobSummary) {
        if (_uiState.value.busyAction != null) return
        viewModelScope.launch {
            _uiState.update { it.copy(busyAction = JobsBusy.TAILOR) }
            when (val res = repository.tailor(job.id)) {
                is ApiResult.Success -> {
                    val pdf = repository.downloadPdf(
                        jobId = job.id,
                        pdfUrl = res.data.pdfUrl,
                        pdfName = res.data.pdfName,
                        resumeId = res.data.resumeId,
                    )
                    when (pdf) {
                        is ApiResult.Success -> {
                            val pages = res.data.pageCount ?: 1
                            _uiState.update {
                                it.copy(
                                    busyAction = null,
                                    toast = JobsToast("Tailored · $pages ${if (pages == 1) "page" else "pages"}"),
                                )
                            }
                            _pdfEvents.tryEmit(JobsPdfEvent(file = pdf.data, share = false))
                        }
                        is ApiResult.Error -> {
                            _uiState.update {
                                it.copy(busyAction = null, toast = JobsToast("Tailored, but download failed: ${pdf.message}", isError = true))
                            }
                        }
                    }
                    if (_uiState.value.selectedId == job.id) reloadDetail(job.id, showSpinner = false)
                }
                is ApiResult.Error -> {
                    _uiState.update { it.copy(busyAction = null, toast = JobsToast(res.message, isError = true)) }
                }
            }
        }
    }

    /** Opens or shares the newest tailored PDF from the loaded detail. */
    fun openLatestPdf(share: Boolean) {
        val state = _uiState.value
        val detail = state.selectedDetail ?: return
        val latest = detail.extras.latestPdf ?: return
        if (state.busyAction != null) return
        viewModelScope.launch {
            _uiState.update { it.copy(busyAction = if (share) JobsBusy.PDF_SHARE else JobsBusy.PDF_OPEN) }
            when (
                val pdf = repository.downloadPdf(
                    jobId = detail.summary.id,
                    pdfUrl = latest.pdfUrl,
                    pdfName = latest.pdfName,
                    resumeId = latest.resumeId,
                )
            ) {
                is ApiResult.Success -> {
                    _uiState.update { it.copy(busyAction = null) }
                    _pdfEvents.tryEmit(JobsPdfEvent(file = pdf.data, share = share))
                }
                is ApiResult.Error -> {
                    _uiState.update { it.copy(busyAction = null, toast = JobsToast(pdf.message, isError = true)) }
                }
            }
        }
    }

    fun startPoll() {
        if (_uiState.value.isPolling) return
        viewModelScope.launch {
            _uiState.update { it.copy(pollRequesting = true) }
            when (val res = repository.startPoll()) {
                is ApiResult.Success -> {
                    _uiState.update {
                        it.copy(
                            pollRequesting = false,
                            poll = res.data.poll ?: it.poll,
                            toast = if (res.data.started == false) JobsToast("A poll is already running") else null,
                        )
                    }
                    watchPollUntilDone()
                }
                is ApiResult.Error -> {
                    _uiState.update { it.copy(pollRequesting = false, toast = JobsToast(res.message, isError = true)) }
                }
            }
        }
    }

    fun reportMessage(message: String, isError: Boolean = false) {
        _uiState.update { it.copy(toast = JobsToast(message, isError = isError)) }
    }

    /** Fallback when SSE is unavailable: check poll state every few seconds while it runs. */
    private fun watchPollUntilDone() {
        if (pollWatchJob?.isActive == true) return
        pollWatchJob = viewModelScope.launch {
            var checks = 0
            while (checks < 150 && _uiState.value.poll?.isRunning == true) {
                delay(4_000L)
                checks++
                val res = repository.pollState()
                if (res is ApiResult.Success) {
                    val poll = res.data.poll ?: continue
                    val wasRunning = _uiState.value.poll?.isRunning == true
                    _uiState.update { it.copy(poll = poll) }
                    if (wasRunning && !poll.isRunning) {
                        onPollFinished(poll)
                        loadListAndStats()
                    }
                }
            }
        }
    }

    private fun onPollFinished(poll: JobsPollState) {
        val err = poll.error?.takeIf { it.isNotBlank() }
        val inserted = poll.lastResult?.get("jobs_inserted")?.toString()?.trim('"')?.toDoubleOrNull()?.toInt()
        val toast = when {
            err != null -> JobsToast("Poll failed: $err", isError = true)
            inserted != null -> JobsToast(if (inserted > 0) "Poll done · $inserted new" else "Poll done · nothing new")
            else -> JobsToast("Poll done")
        }
        _uiState.update { it.copy(toast = toast) }
    }

    private fun startStream() {
        if (sseJob?.isActive == true) return
        sseJob = viewModelScope.launch {
            repository.events()
                .catch { /* SSE reconnects internally; nothing to surface */ }
                .collect { ev ->
                    val prevRunning = _uiState.value.poll?.isRunning == true
                    ev.poll?.let { poll -> _uiState.update { it.copy(poll = poll) } }
                    val nowRunning = ev.poll?.isRunning == true
                    if (ev.type == "poll_done" || ev.type == "poll_failed" || (prevRunning && ev.poll != null && !nowRunning)) {
                        ev.poll?.let { if (prevRunning) onPollFinished(it) }
                    }
                    val selected = _uiState.value.selectedId
                    val touchesDetail = selected != null && (ev.jobId == null || ev.jobId == selected)
                    scheduleRefresh(includeDetail = touchesDetail && ev.type != "poll_started")
                }
        }
    }

    /** Debounced (500 ms) list + stats refresh, optionally reloading the open detail. */
    private fun scheduleRefresh(includeDetail: Boolean) {
        if (includeDetail) pendingDetailRefresh = true
        debounceJob?.cancel()
        debounceJob = viewModelScope.launch {
            delay(500L)
            val reloadDetail = pendingDetailRefresh
            pendingDetailRefresh = false
            loadListAndStats()
            if (reloadDetail) _uiState.value.selectedId?.let { reloadDetail(it, showSpinner = false) }
        }
    }

    private suspend fun loadListAndStats() {
        val filters = _uiState.value.filters
        coroutineScope {
            val listDeferred = async { repository.list(filters) }
            val statsDeferred = async { repository.stats() }
            val list = listDeferred.await()
            val stats = statsDeferred.await()
            _uiState.update { cur ->
                // Drop a stale response if filters changed while loading.
                if (cur.filters != filters) return@update cur
                var next = cur
                when (list) {
                    is ApiResult.Success -> {
                        next = next.copy(
                            jobs = list.data.jobs.orEmpty().distinctBy { it.id },
                            total = list.data.total,
                            loaded = true,
                            listError = null,
                            unavailable = list.data.available == false,
                        )
                    }
                    is ApiResult.Error -> {
                        next = next.copy(
                            loaded = true,
                            listError = list.message,
                            unavailable = list.statusCode == 503,
                        )
                    }
                }
                if (stats is ApiResult.Success) {
                    next = next.copy(stats = stats.data, poll = stats.data.poll ?: next.poll)
                }
                next
            }
        }
        if (_uiState.value.poll?.isRunning == true) watchPollUntilDone()
    }

    private fun reloadDetail(jobId: Long, showSpinner: Boolean) {
        detailJob?.cancel()
        detailJob = viewModelScope.launch {
            if (showSpinner) _uiState.update { it.copy(detailLoading = true) }
            val res = repository.detail(jobId)
            _uiState.update { cur ->
                if (cur.selectedId != jobId) return@update cur
                when (res) {
                    is ApiResult.Success -> cur.copy(
                        detail = res.data,
                        detailLoading = false,
                        detailError = null,
                        jobs = cur.jobs.map { if (it.id == jobId) res.data.summary else it },
                    )
                    is ApiResult.Error -> cur.copy(detailLoading = false, detailError = res.message)
                }
            }
        }
    }

    private fun neighbourOf(jobId: Long): Long? {
        val jobs = _uiState.value.jobs
        val idx = jobs.indexOfFirst { it.id == jobId }
        if (idx < 0) return null
        return jobs.getOrNull(idx + 1)?.id ?: jobs.getOrNull(idx - 1)?.id
    }

    override fun onCleared() {
        onPause()
        super.onCleared()
    }
}
