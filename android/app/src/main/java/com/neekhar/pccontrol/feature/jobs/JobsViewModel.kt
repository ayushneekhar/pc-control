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
    val profileId: String = JobsProfileIds.DEFAULT,
    val defaultProfileId: String = JobsProfileIds.DEFAULT,
    val canSwitchProfiles: Boolean = true,
    val profiles: List<JobsProfile> = FallbackJobsProfiles,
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
    val selectedSeed: JobSummary? = null,
    val detail: JobDetail? = null,
    val detailLoading: Boolean = false,
    val detailError: String? = null,
    val busyAction: String? = null,
    val toast: JobsToast? = null,
) {
    val isPolling: Boolean get() = pollRequesting || poll?.isRunning == true

    /** Active profile entry (server list, or the built-in fallback for unknown servers). */
    val activeProfile: JobsProfile
        get() = profiles.firstOrNull { it.id == profileId }
            ?: FallbackJobsProfiles.firstOrNull { it.id == profileId }
            ?: JobsProfile(id = profileId)

    /** True when the active profile is a law engine (Amrita). */
    val isLaw: Boolean get() = activeProfile.isLaw

    /** Year-of-study filter: [LawEligibility.MY_YEAR] by default on the law board, null on SWE. */
    val selectedEligibility: String? get() = if (isLaw) filters.eligibility else null

    /** Selected job: full detail when loaded, else the list row or navigation seed. */
    val selectedSummary: JobSummary?
        get() {
            val id = selectedId ?: return null
            return detail?.summary?.takeIf { it.id == id }
                ?: jobs.firstOrNull { it.id == id }
                ?: selectedSeed?.takeIf { it.id == id }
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
    private var resumed = false
    private var streamLive = false
    private var pendingDetailRefresh = false

    private var profilesJob: Job? = null
    private var lastConfiguredScope: Pair<String, Boolean>? = null

    /**
     * Binds the board to the active authenticated user's scope.
     * - For `member` (`canSwitchProfiles = false`): locks strictly to [defaultProfile] (e.g. `amrita`).
     * - For `admin` (`canSwitchProfiles = true`): defaults to [defaultProfile] (`ayush`) on scope change
     *   without clobbering an explicit manual peek during the same session.
     */
    fun configureUserScope(defaultProfile: String, canSwitchProfiles: Boolean) {
        val target = JobsProfileIds.normalize(defaultProfile) ?: JobsProfileIds.DEFAULT
        val scopeKey = target to canSwitchProfiles
        val cur = _uiState.value
        val scopeChanged = lastConfiguredScope != scopeKey
        lastConfiguredScope = scopeKey

        if (!scopeChanged && (canSwitchProfiles || cur.profileId == target)) {
            return
        }

        val nextProfile = if (!canSwitchProfiles || scopeChanged) target else cur.profileId
        val nextProfiles = if (canSwitchProfiles) {
            cur.profiles
        } else {
            cur.profiles.filter { it.id == target }.ifEmpty {
                FallbackJobsProfiles.filter { it.id == target }
            }
        }
        val profileChanged = cur.profileId != nextProfile
        if (profileChanged) {
            listJob?.cancel()
            detailJob?.cancel()
            debounceJob?.cancel()
            pollWatchJob?.cancel()
            pollWatchJob = null
            pendingDetailRefresh = false
            _uiState.update {
                val base = JobsUiState(
                    profileId = nextProfile,
                    defaultProfileId = target,
                    canSwitchProfiles = canSwitchProfiles,
                    profiles = nextProfiles,
                )
                base.copy(filters = JobsFilters.defaultsFor(profile = nextProfile, isLaw = base.isLaw))
            }
            if (resumed) refresh(userInitiated = false)
        } else {
            _uiState.update {
                it.copy(
                    defaultProfileId = target,
                    canSwitchProfiles = canSwitchProfiles,
                    profiles = nextProfiles,
                )
            }
        }
    }

    fun onResume() {
        resumed = true
        startStream()
        loadProfiles()
        refresh(userInitiated = false)
    }

    /**
     * Applies a deep-link / route profile. `null` or an unknown id keeps the current profile.
     * Non-admin members are strictly locked to [JobsUiState.defaultProfileId].
     */
    fun applyInitialProfile(profile: String?) {
        val id = JobsProfileIds.normalize(profile) ?: return
        val cur = _uiState.value
        if (!cur.canSwitchProfiles && id != cur.defaultProfileId) return
        selectProfile(id)
    }

    /**
     * Switches the Jobs profile: clears the list, stats, poll state and detail selection, resets the
     * filters to that profile's defaults, then reloads list + stats.
     */
    fun selectProfile(profileId: String) {
        val id = JobsProfileIds.normalize(profileId) ?: return
        val curState = _uiState.value
        if (!curState.canSwitchProfiles && id != curState.defaultProfileId) return
        if (curState.profileId == id) return
        listJob?.cancel()
        detailJob?.cancel()
        debounceJob?.cancel()
        pollWatchJob?.cancel()
        pollWatchJob = null
        pendingDetailRefresh = false
        _uiState.update { cur ->
            val next = JobsUiState(
                profileId = id,
                defaultProfileId = cur.defaultProfileId,
                canSwitchProfiles = cur.canSwitchProfiles,
                profiles = cur.profiles,
            )
            next.copy(filters = JobsFilters.defaultsFor(profile = id, isLaw = next.isLaw))
        }
        refresh(userInitiated = false)
    }

    /** Best-effort profile list (labels, kind, availability). Older servers keep the fallback list. */
    private fun loadProfiles() {
        if (profilesJob?.isActive == true) return
        profilesJob = viewModelScope.launch {
            val res = repository.profiles()
            if (res is ApiResult.Success) {
                val known = res.data.profiles.orEmpty().filter { it.id in JobsProfileIds.KNOWN }
                if (known.isNotEmpty()) {
                    _uiState.update { cur ->
                        val merged = if (cur.canSwitchProfiles) {
                            FallbackJobsProfiles.map { fb -> known.firstOrNull { it.id == fb.id } ?: fb }
                        } else {
                            known.filter { it.id == cur.defaultProfileId }.ifEmpty {
                                FallbackJobsProfiles.filter { it.id == cur.defaultProfileId }
                            }
                        }
                        val next = cur.copy(profiles = merged)
                        // Kind can only change if the server disagrees with the fallback: realign the comp floor default.
                        if (next.isLaw != cur.isLaw && !cur.filters.isNarrowed) {
                            next.copy(filters = JobsFilters.defaultsFor(profile = cur.profileId, isLaw = next.isLaw))
                        } else {
                            next
                        }
                    }
                }
            }
        }
    }

    fun onPause() {
        resumed = false
        streamLive = false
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

    /** Law source filter: null = all, else [LawSourceType.LIVE_POSTING] / [LawSourceType.FIRM_PORTAL]. */
    fun setSourceType(sourceType: String?) = updateFilters { it.copy(sourceType = sourceType) }
    fun toggleOpportunityType(type: String) = updateFilters {
        it.copy(opportunityTypes = if (type in it.opportunityTypes) it.opportunityTypes - type else it.opportunityTypes + type)
    }
    fun toggleFirmTier(tier: String) = updateFilters {
        it.copy(firmTiers = if (tier in it.firmTiers) it.firmTiers - tier else it.firmTiers + tier)
    }

    /** Law year-of-study filter (single select, one of [LawEligibility.OPTIONS]). Ignored on SWE. */
    fun setEligibility(eligibility: String) {
        if (!_uiState.value.isLaw) return
        if (LawEligibility.OPTIONS.none { it.first == eligibility }) return
        if (_uiState.value.filters.eligibility == eligibility) return
        updateFilters { it.copy(eligibility = eligibility) }
    }

    /** Single-select law city: tapping the active city clears it. */
    fun toggleLawCity(city: String) = updateFilters { it.copy(lawCity = if (it.lawCity == city) null else city) }

    /** Resets every chip to the active profile's defaults. */
    fun clearFilters() {
        val state = _uiState.value
        updateFilters { JobsFilters.defaultsFor(profile = state.profileId, isLaw = state.isLaw) }
    }

    private fun updateFilters(transform: (JobsFilters) -> JobsFilters) {
        _uiState.update { it.copy(filters = transform(it.filters)) }
        refresh(userInitiated = false)
    }

    /**
     * Jumps directly to a specific job (e.g. tapping a Job Context Card in Chat), switching profile
     * first if needed and allowed by RBAC, seeding the header immediately, and fetching full detail.
     */
    fun openJob(profile: String?, jobId: Long, seed: JobSummary? = null) {
        if (jobId <= 0L) return
        val cur = _uiState.value
        val targetProfile = JobsProfileIds.normalize(profile)
            ?.takeIf { cur.canSwitchProfiles || it == cur.defaultProfileId }
            ?: cur.profileId
        if (cur.profileId != targetProfile) {
            listJob?.cancel()
            detailJob?.cancel()
            debounceJob?.cancel()
            pollWatchJob?.cancel()
            pollWatchJob = null
            pendingDetailRefresh = false
            _uiState.update { state ->
                val next = JobsUiState(
                    profileId = targetProfile,
                    defaultProfileId = state.defaultProfileId,
                    canSwitchProfiles = state.canSwitchProfiles,
                    profiles = state.profiles,
                    selectedId = jobId,
                    selectedSeed = seed,
                    detailLoading = true,
                )
                next.copy(filters = JobsFilters.defaultsFor(profile = targetProfile, isLaw = next.isLaw))
            }
            refresh(userInitiated = false)
            reloadDetail(jobId, showSpinner = true)
        } else {
            _uiState.update {
                it.copy(
                    selectedId = jobId,
                    selectedSeed = seed ?: it.selectedSeed?.takeIf { s -> s.id == jobId },
                    detailError = null,
                    busyAction = null,
                )
            }
            reloadDetail(jobId, showSpinner = _uiState.value.selectedDetail == null)
        }
    }

    fun select(jobId: Long) {
        if (_uiState.value.selectedId == jobId && _uiState.value.selectedDetail != null) return
        _uiState.update {
            it.copy(
                selectedId = jobId,
                selectedSeed = null,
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
            it.copy(
                selectedId = null,
                selectedSeed = null,
                detail = null,
                detailLoading = false,
                detailError = null,
                busyAction = null,
            )
        }
    }

    fun dismissToast() {
        _uiState.update { it.copy(toast = null) }
    }

    fun setStatus(job: JobSummary, status: JobStatus, advanceAfterSkip: Boolean = false) {
        if (_uiState.value.busyAction != null) return
        if (job.jobStatus == status) return
        val profile = _uiState.value.profileId
        viewModelScope.launch {
            _uiState.update { it.copy(busyAction = JobsBusy.status(status)) }
            when (val res = repository.setStatus(job.id, status, profile = profile)) {
                is ApiResult.Success -> {
                    if (_uiState.value.profileId != profile) {
                        _uiState.update { it.copy(busyAction = null) }
                        return@launch
                    }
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
        val profile = _uiState.value.profileId
        viewModelScope.launch {
            _uiState.update { it.copy(busyAction = JobsBusy.BLOCK) }
            when (val res = repository.blockCompany(domain, profile = profile)) {
                is ApiResult.Success -> {
                    if (_uiState.value.profileId != profile) {
                        _uiState.update { it.copy(busyAction = null) }
                        return@launch
                    }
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
        val profile = _uiState.value.profileId
        viewModelScope.launch {
            _uiState.update { it.copy(busyAction = JobsBusy.TAILOR) }
            when (val res = repository.tailor(job.id, profile = profile)) {
                is ApiResult.Success -> {
                    val pdf = repository.downloadPdf(
                        jobId = job.id,
                        pdfUrl = res.data.pdfUrl,
                        pdfName = res.data.pdfName,
                        resumeId = res.data.resumeId,
                        profile = profile,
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
                    if (_uiState.value.profileId == profile && _uiState.value.selectedId == job.id) {
                        reloadDetail(job.id, showSpinner = false)
                    }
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
        val profile = state.profileId
        viewModelScope.launch {
            _uiState.update { it.copy(busyAction = if (share) JobsBusy.PDF_SHARE else JobsBusy.PDF_OPEN) }
            when (
                val pdf = repository.downloadPdf(
                    jobId = detail.summary.id,
                    pdfUrl = latest.pdfUrl,
                    pdfName = latest.pdfName,
                    resumeId = latest.resumeId,
                    profile = profile,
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
        val profile = _uiState.value.profileId
        viewModelScope.launch {
            _uiState.update { it.copy(pollRequesting = true) }
            when (val res = repository.startPoll(profile = profile)) {
                is ApiResult.Success -> {
                    if (_uiState.value.profileId != profile) {
                        _uiState.update { it.copy(pollRequesting = false) }
                        return@launch
                    }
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
        if (!resumed || streamLive || pollWatchJob?.isActive == true || _uiState.value.poll?.isRunning != true) return
        val profile = _uiState.value.profileId
        pollWatchJob = viewModelScope.launch {
            var checks = 0
            while (checks < 150 && _uiState.value.poll?.isRunning == true) {
                delay(4_000L)
                checks++
                val res = repository.pollState(profile = profile)
                if (_uiState.value.profileId != profile) break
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
            var needsCatchUp = false
            fun disconnected() {
                streamLive = false
                needsCatchUp = true
                watchPollUntilDone()
            }
            repository.events(::disconnected)
                .catch { disconnected() }
                .collect { ev ->
                    streamLive = true
                    pollWatchJob?.cancel()
                    pollWatchJob = null
                    val active = _uiState.value.profileId
                    // The snapshot carries every profile's poll state; other events only refresh their own profile.
                    val evPoll = if (ev.type == "snapshot") {
                        ev.polls?.get(active) ?: ev.poll.takeIf { ev.profileId == active }
                    } else {
                        if (ev.profileId != active) return@collect
                        ev.poll
                    }
                    val prevRunning = _uiState.value.poll?.isRunning == true
                    evPoll?.let { poll -> _uiState.update { it.copy(poll = poll) } }
                    val nowRunning = evPoll?.isRunning == true
                    if (ev.type == "poll_done" || ev.type == "poll_failed" || (prevRunning && evPoll != null && !nowRunning)) {
                        evPoll?.let { if (prevRunning) onPollFinished(it) }
                    }
                    // onResume has already requested the list and stats for the initial snapshot.
                    if (ev.type == "snapshot" && !needsCatchUp && !prevRunning) return@collect
                    needsCatchUp = false
                    if (ev.type == "poll_started") return@collect
                    val selected = _uiState.value.selectedId
                    val touchesDetail = selected != null && (ev.jobId == null || ev.jobId == selected)
                    scheduleRefresh(includeDetail = touchesDetail)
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
            val statsDeferred = async { repository.stats(profile = filters.profile) }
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
        val profile = _uiState.value.profileId
        detailJob = viewModelScope.launch {
            if (showSpinner) _uiState.update { it.copy(detailLoading = true) }
            val res = repository.detail(jobId, profile = profile)
            _uiState.update { cur ->
                if (cur.selectedId != jobId || cur.profileId != profile) return@update cur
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
        profilesJob?.cancel()
        super.onCleared()
    }
}
