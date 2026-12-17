package com.neekhar.pccontrol.feature.tvremote

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.neekhar.pccontrol.core.network.ApiResult
import com.neekhar.pccontrol.core.storage.AppPrefs
import com.neekhar.pccontrol.feature.watch.player.WatchChapter
import com.neekhar.pccontrol.feature.watch.player.WatchMediaSegment
import com.neekhar.pccontrol.feature.watch.player.WatchPlayerHelpers
import com.neekhar.pccontrol.feature.watch.player.WatchPlayerRepository
import com.neekhar.pccontrol.feature.watch.player.WatchRemoteSubtitle
import com.neekhar.pccontrol.feature.watch.player.WatchSubtitleCue
import com.neekhar.pccontrol.feature.watch.player.WatchTrickplayInfo
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayHelpers
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayOpenGroup
import kotlin.math.roundToLong
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@Immutable
data class TvRemoteUiState(
    val session: TvSessionResponse? = null,
    val availableDevices: List<TvDeviceInfo> = emptyList(),
    val loadingDevices: Boolean = false,
    val selectedSessionId: String? = null,
    val selectedDeviceName: String? = null,
    val loaded: Boolean = false,
    val refreshing: Boolean = false,
    val liveConnected: Boolean = false,
    val error: String? = null,
    val commandError: String? = null,
    val commandBusy: Boolean = false,
    val interpolatedPositionSeconds: Double = 0.0,
    val isScrubbing: Boolean = false,
    val scrubPositionSeconds: Float = 0f,
    val showRemainingTime: Boolean = true,
    val clockEpochMs: Long = System.currentTimeMillis(),
    val resolvedTrickplay: WatchTrickplayInfo? = null,
    val subtitleSearchAvailable: Boolean = false,
    val subtitleSearchOpen: Boolean = false,
    val subtitleSearchLanguage: String = "eng",
    val subtitleSearchLoading: Boolean = false,
    val subtitleSearchError: String? = null,
    val subtitleSearchResults: List<WatchRemoteSubtitle> = emptyList(),
    val subtitleSearchMediaFileName: String? = null,
    val downloadingSubtitleId: String? = null,
    val newlyDownloadedSubtitleIndex: Int? = null,
    val subtitleOffsetSeconds: Double = 0.0,
    val subtitleOffsetApplying: Boolean = false,
    val subtitleOffsetError: String? = null,
    val subtitleSyncOpen: Boolean = false,
    val subtitleAutoSyncBusy: Boolean = false,
    val subtitleAutoSyncResultText: String? = null,
    val subtitleSaveBusy: Boolean = false,
    val subtitleRestoreBusy: Boolean = false,
    val subtitleHasBackup: Boolean = false,
    val subtitleCanWriteFile: Boolean = false,
    val subtitleCuesLoading: Boolean = false,
    val subtitleCuesError: String? = null,
    val subtitleCues: List<WatchSubtitleCue> = emptyList(),
    val projectorPowerState: ProjectorPowerStatus = ProjectorPowerStatus.UNKNOWN,
    val projectorName: String = "Lumio Arc 7",
    val projectorPowerLoading: Boolean = false,
    val projectorPowerBusy: Boolean = false,
    val projectorPowerPendingAction: String? = null,
    val projectorPowerError: String? = null,
    val activeTab: TvRemoteTab = TvRemoteTab.NOW_PLAYING,
    val remoteInputMode: ProjectorRemoteInputMode = ProjectorRemoteInputMode.DPAD,
    val projectorRemoteStatus: ProjectorRemoteStatusResponse? = null,
    val projectorRemoteLoading: Boolean = false,
    val projectorRemotePairingBusy: Boolean = false,
    val projectorRemoteError: String? = null,
    val projectorRemoteSendingText: Boolean = false,
    val projectorRemoteLaunchingApp: String? = null,
    val syncPlayGroups: List<SyncPlayOpenGroup> = emptyList(),
) {
    val activeSyncPlayGroup: SyncPlayOpenGroup?
        get() = SyncPlayHelpers.findGroupForTvSession(
            groups = syncPlayGroups,
            sessionId = session?.sessionId,
            nowPlayingItemId = session?.nowPlaying?.itemId,
            nowPlayingSeriesId = session?.nowPlaying?.seriesId,
            deviceName = deviceName,
        )
    val isProjectorOn: Boolean
        get() = projectorPowerState == ProjectorPowerStatus.ON

    val projectorPowerActionLabel: String?
        get() = when {
            !projectorPowerBusy -> null
            projectorPowerPendingAction == "on" -> "Waking $projectorName…"
            projectorPowerPendingAction == "off" -> "Putting $projectorName to sleep…"
            else -> "Updating projector power…"
        }
    val connected: Boolean
        get() = session?.connected == true

    val isPlaying: Boolean
        get() = session?.connected == true && session.isPlaying && session.nowPlaying != null

    val isPaused: Boolean
        get() = session?.isPaused == true

    val deviceName: String
        get() = session?.deviceName?.takeIf { it.isNotBlank() }
            ?: selectedDeviceName?.takeIf { it.isNotBlank() }
            ?: "TV"

    val connectedDeviceName: String?
        get() = if (session?.connected == true) {
            session.deviceName.takeIf { it.isNotBlank() }
        } else {
            null
        }

    val durationSeconds: Double
        get() = session?.durationSeconds?.coerceAtLeast(0.0) ?: 0.0

    val displayedPositionSeconds: Double
        get() = if (isScrubbing) scrubPositionSeconds.toDouble() else interpolatedPositionSeconds

    val segments: List<WatchMediaSegment>
        get() = session?.segments.orEmpty()

    val chapters: List<WatchChapter>
        get() = session?.chapters.orEmpty()

    val displayedPositionMs: Long
        get() = (displayedPositionSeconds * 1_000.0).toLong().coerceAtLeast(0L)

    val effectivePlaybackRate: Float
        get() = session?.playbackRate?.takeIf { it.isFinite() && it > 0f } ?: 1.0f

    val skipNavMode: TvSkipNavMode
        get() = TvRemoteFormatters.resolveSkipNavMode(session?.nowPlaying, chapters)

    val activeChapterTitle: String?
        get() = if (isPlaying && chapters.isNotEmpty()) {
            WatchPlayerHelpers.activeChapterTitle(chapters, displayedPositionMs)
        } else {
            null
        }

    val activeSegment: WatchMediaSegment?
        get() = if (isPlaying && session?.canSeek == true) {
            WatchPlayerHelpers.activeSegment(segments, displayedPositionMs)
        } else {
            null
        }
}

class TvRemoteViewModel(
    private val repository: TvRemoteRepository,
    private val prefs: AppPrefs? = null,
    private val watchPlayerRepository: WatchPlayerRepository? = null,
    private val appContext: Context? = null,
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        TvRemoteUiState(
            selectedDeviceName = prefs?.current?.value?.lastTvDeviceName,
            subtitleSearchAvailable = watchPlayerRepository != null,
        ),
    )
    val uiState: StateFlow<TvRemoteUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            TvMediaControlController.serviceSessionUpdates.collect { session ->
                applySessionPayload(
                    data = session,
                    devices = null,
                    fromMediaService = true,
                )
            }
        }
    }

    private var fullScreenActive: Boolean = false
    private val miniBarOwners = mutableSetOf<String>()

    private var streamJob: Job? = null
    private var activeStreamTarget: Pair<String?, String?>? = null
    private var tickJob: Job? = null
    private var tickJobPlayingMode: Boolean = false
    private var resyncJob: Job? = null
    private var clearCommandErrorJob: Job? = null
    private var subtitleSearchJob: Job? = null
    private var subtitleOffsetDebounceJob: Job? = null
    private var subtitleCuesJob: Job? = null
    private var subtitleAutoSyncJob: Job? = null
    private var subtitleSaveJob: Job? = null
    private var subtitleRestoreJob: Job? = null
    private var projectorPowerJob: Job? = null
    private var clearProjectorErrorJob: Job? = null
    private var postWakeRefreshJob: Job? = null
    private var projectorRemoteKeyRefreshJob: Job? = null
    private var clearRemoteErrorJob: Job? = null
    private var syncPlayPollJob: Job? = null
    private var seekPositionLockUntilMs: Long = 0L

    private data class PinnedSubtitleTracks(
        val itemId: String,
        val tracks: List<TvSubtitleTrack>,
        val pinnedAtElapsedMs: Long,
    )

    // Preserves newly downloaded subtitle tracks briefly against any transient stale /Sessions snapshot
    private var pinnedDownloadedTracks: PinnedSubtitleTracks? = null

    fun resolveImageUrl(pathOrUrl: String?): String? = repository.resolveImageUrl(pathOrUrl)

    fun setFullScreenActive(active: Boolean) {
        if (fullScreenActive == active) return
        fullScreenActive = active
        reconcileLiveConnection(forceRestart = false)
        if (active) {
            refreshProjectorPower(forceRefresh = false)
            if (_uiState.value.projectorRemoteStatus == null || !_uiState.value.liveConnected) {
                refreshProjectorRemoteStatus()
            }
        }
    }

    fun selectTab(tab: TvRemoteTab) {
        if (_uiState.value.activeTab == tab) return
        _uiState.update { it.copy(activeTab = tab, projectorRemoteError = null) }
        if (tab == TvRemoteTab.REMOTE && (_uiState.value.projectorRemoteStatus == null || !_uiState.value.liveConnected)) {
            refreshProjectorRemoteStatus()
        }
    }

    fun selectRemoteInputMode(mode: ProjectorRemoteInputMode) {
        _uiState.update { it.copy(remoteInputMode = mode) }
    }

    fun refreshProjectorRemoteStatus() {
        viewModelScope.launch {
            fetchProjectorRemoteStatusInternal()
        }
    }

    private suspend fun fetchProjectorRemoteStatusInternal() {
        _uiState.update { it.copy(projectorRemoteLoading = true) }
        when (val res = repository.getProjectorRemoteStatus()) {
            is ApiResult.Success -> {
                _uiState.update { cur ->
                    cur.copy(
                        projectorRemoteStatus = res.data,
                        projectorRemoteLoading = false,
                    )
                }
            }
            is ApiResult.Error -> {
                _uiState.update { cur ->
                    cur.copy(projectorRemoteLoading = false)
                }
            }
        }
    }

    private fun showRemoteError(message: String) {
        clearRemoteErrorJob?.cancel()
        _uiState.update { it.copy(projectorRemoteError = message) }
        clearRemoteErrorJob = viewModelScope.launch {
            delay(5_000L)
            _uiState.update { it.copy(projectorRemoteError = null) }
        }
    }

    fun startProjectorRemotePairing() {
        if (_uiState.value.projectorRemotePairingBusy) return
        clearRemoteErrorJob?.cancel()
        viewModelScope.launch {
            _uiState.update { it.copy(projectorRemotePairingBusy = true, projectorRemoteError = null) }
            when (val res = repository.startProjectorRemotePairing()) {
                is ApiResult.Success -> {
                    _uiState.update { cur ->
                        val prev = cur.projectorRemoteStatus ?: ProjectorRemoteStatusResponse(ok = true)
                        cur.copy(
                            projectorRemotePairingBusy = false,
                            projectorRemoteError = null,
                            projectorRemoteStatus = prev.copy(
                                pairingActive = res.data.pairingActive,
                                ip = res.data.ip ?: prev.ip,
                                error = null,
                            ),
                        )
                    }
                }
                is ApiResult.Error -> {
                    _uiState.update { it.copy(projectorRemotePairingBusy = false) }
                    showRemoteError(res.message)
                }
            }
        }
    }

    fun finishProjectorRemotePairing(code: String) {
        val cleaned = code.trim().replace(" ", "").replace("-", "")
        if (cleaned.isEmpty() || _uiState.value.projectorRemotePairingBusy) return
        clearRemoteErrorJob?.cancel()
        viewModelScope.launch {
            _uiState.update { it.copy(projectorRemotePairingBusy = true, projectorRemoteError = null) }
            when (val res = repository.finishProjectorRemotePairing(cleaned)) {
                is ApiResult.Success -> {
                    _uiState.update { cur ->
                        cur.copy(
                            projectorRemotePairingBusy = false,
                            projectorRemoteError = null,
                            projectorRemoteStatus = res.data,
                        )
                    }
                }
                is ApiResult.Error -> {
                    _uiState.update { cur ->
                        val prev = cur.projectorRemoteStatus
                        cur.copy(
                            projectorRemotePairingBusy = false,
                            projectorRemoteStatus = prev?.copy(pairingActive = false),
                        )
                    }
                    showRemoteError(res.message)
                }
            }
        }
    }

    fun cancelProjectorRemotePairing() {
        _uiState.update { cur ->
            cur.copy(
                projectorRemotePairingBusy = false,
                projectorRemoteError = null,
                projectorRemoteStatus = cur.projectorRemoteStatus?.copy(pairingActive = false),
            )
        }
        viewModelScope.launch {
            fetchProjectorRemoteStatusInternal()
        }
    }

    fun unpairProjectorRemote() {
        if (_uiState.value.projectorRemotePairingBusy) return
        clearRemoteErrorJob?.cancel()
        viewModelScope.launch {
            _uiState.update { it.copy(projectorRemotePairingBusy = true, projectorRemoteError = null) }
            when (val res = repository.unpairProjectorRemote()) {
                is ApiResult.Success -> {
                    _uiState.update { cur ->
                        cur.copy(
                            projectorRemotePairingBusy = false,
                            projectorRemoteError = null,
                            projectorRemoteStatus = res.data,
                        )
                    }
                }
                is ApiResult.Error -> {
                    _uiState.update { it.copy(projectorRemotePairingBusy = false) }
                    showRemoteError(res.message)
                }
            }
        }
    }

    fun sendProjectorRemoteKey(key: String, direction: String = "SHORT") {
        viewModelScope.launch {
            when (val res = repository.sendProjectorRemoteKey(key = key, direction = direction)) {
                is ApiResult.Success -> {
                    if (_uiState.value.projectorRemoteError != null) {
                        _uiState.update { it.copy(projectorRemoteError = null) }
                    }
                    if (!_uiState.value.liveConnected && direction != "END_LONG" && (
                            key == "VOLUME_UP" ||
                                key == "VOLUME_DOWN" ||
                                key == "MUTE" ||
                                key == "VOLUME_MUTE" ||
                                key == "DPAD_CENTER" ||
                                key == "SEARCH" ||
                                key == "BACK" ||
                                key == "HOME" ||
                                key == "ENTER"
                            )
                    ) {
                        projectorRemoteKeyRefreshJob?.cancel()
                        projectorRemoteKeyRefreshJob = viewModelScope.launch {
                            delay(350L)
                            fetchProjectorRemoteStatusInternal()
                        }
                    }
                }
                is ApiResult.Error -> {
                    if (direction != "END_LONG") {
                        showRemoteError(res.message)
                    }
                }
            }
        }
    }

    fun sendProjectorRemoteText(text: String, onSuccess: () -> Unit = {}) {
        if (text.isEmpty() || _uiState.value.projectorRemoteSendingText) return
        clearRemoteErrorJob?.cancel()
        viewModelScope.launch {
            _uiState.update { it.copy(projectorRemoteSendingText = true, projectorRemoteError = null) }
            when (val res = repository.sendProjectorRemoteText(text)) {
                is ApiResult.Success -> {
                    _uiState.update { it.copy(projectorRemoteSendingText = false) }
                    onSuccess()
                }
                is ApiResult.Error -> {
                    _uiState.update { it.copy(projectorRemoteSendingText = false) }
                    showRemoteError(res.message)
                }
            }
        }
    }

    fun launchProjectorRemoteApp(app: String) {
        if (app.isBlank() || _uiState.value.projectorRemoteLaunchingApp != null) return
        clearRemoteErrorJob?.cancel()
        viewModelScope.launch {
            _uiState.update { it.copy(projectorRemoteLaunchingApp = app, projectorRemoteError = null) }
            when (val res = repository.launchProjectorRemoteApp(app)) {
                is ApiResult.Success -> {
                    _uiState.update { it.copy(projectorRemoteLaunchingApp = null) }
                    delay(1_200L)
                    fetchProjectorRemoteStatusInternal()
                }
                is ApiResult.Error -> {
                    _uiState.update { it.copy(projectorRemoteLaunchingApp = null) }
                    showRemoteError(res.message)
                }
            }
        }
    }

    fun setMiniBarOwnerActive(owner: String, active: Boolean) {
        val changed = if (active) miniBarOwners.add(owner) else miniBarOwners.remove(owner)
        if (!changed) return
        reconcileLiveConnection(forceRestart = false)
    }

    fun refreshNow(userInitiated: Boolean = false) {
        viewModelScope.launch {
            if (userInitiated) {
                _uiState.update { it.copy(refreshing = true, commandError = null, projectorPowerError = null) }
            }
            fetchDevicesInternal()
            fetchSessionInternal()
            fetchProjectorPowerInternal(forceRefresh = userInitiated)
            fetchProjectorRemoteStatusInternal()
            fetchSyncPlayGroupsInternal()
            if (userInitiated) {
                _uiState.update { it.copy(refreshing = false) }
            }
        }
    }

    fun refreshProjectorPower(forceRefresh: Boolean = false) {
        viewModelScope.launch {
            fetchProjectorPowerInternal(forceRefresh = forceRefresh)
        }
    }

    fun powerOnProjector() {
        setProjectorPowerInternal("on")
    }

    fun powerOffProjector() {
        setProjectorPowerInternal("off")
    }

    fun toggleProjectorPower() {
        val cur = _uiState.value
        if (cur.projectorPowerBusy) return
        val action = if (cur.isProjectorOn) "off" else "on"
        setProjectorPowerInternal(action)
    }

    private suspend fun fetchProjectorPowerInternal(forceRefresh: Boolean) {
        if (_uiState.value.projectorPowerBusy) return
        _uiState.update { it.copy(projectorPowerLoading = true) }
        when (val res = repository.getProjectorPower(refresh = forceRefresh)) {
            is ApiResult.Success -> {
                val data = res.data
                _uiState.update { cur ->
                    cur.copy(
                        projectorPowerState = ProjectorPowerStatus.fromApi(data.state),
                        projectorName = data.name?.takeIf { it.isNotBlank() } ?: cur.projectorName,
                        projectorPowerLoading = false,
                    )
                }
            }
            is ApiResult.Error -> {
                _uiState.update { it.copy(projectorPowerLoading = false) }
            }
        }
    }

    private fun setProjectorPowerInternal(action: String) {
        if (_uiState.value.projectorPowerBusy) return
        clearProjectorErrorJob?.cancel()
        postWakeRefreshJob?.cancel()
        projectorPowerJob?.cancel()
        projectorPowerJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    projectorPowerBusy = true,
                    projectorPowerPendingAction = action,
                    projectorPowerError = null,
                )
            }
            when (val res = repository.setProjectorPower(action)) {
                is ApiResult.Success -> {
                    val data = res.data
                    val nextState = ProjectorPowerStatus.fromApi(data.state)
                    _uiState.update { cur ->
                        cur.copy(
                            projectorPowerState = nextState,
                            projectorName = data.name?.takeIf { it.isNotBlank() } ?: cur.projectorName,
                            projectorPowerBusy = false,
                            projectorPowerPendingAction = null,
                            projectorPowerError = null,
                        )
                    }
                    if (action == "on") {
                        // When SSE is connected, server pushes live `projector_remote` and `session`
                        // frames automatically on wake; only run fallback refresh if disconnected.
                        if (!_uiState.value.liveConnected) {
                            postWakeRefreshJob = viewModelScope.launch {
                                delay(2_500L)
                                fetchDevicesInternal()
                                fetchSessionInternal()
                                fetchProjectorRemoteStatusInternal()
                            }
                        }
                    } else if (!_uiState.value.liveConnected) {
                        scheduleResync(delayMs = 1_500L)
                    }
                }
                is ApiResult.Error -> {
                    _uiState.update { cur ->
                        cur.copy(
                            projectorPowerBusy = false,
                            projectorPowerPendingAction = null,
                            projectorPowerError = res.message,
                        )
                    }
                    clearProjectorErrorJob = viewModelScope.launch {
                        delay(6_000L)
                        _uiState.update { it.copy(projectorPowerError = null) }
                    }
                }
            }
        }
    }

    fun refreshDevices() {
        viewModelScope.launch {
            fetchDevicesInternal()
        }
    }

    suspend fun fetchActiveDevices(): ApiResult<List<TvDeviceInfo>> {
        _uiState.update { it.copy(loadingDevices = true) }
        return when (val res = repository.getDevices()) {
            is ApiResult.Success -> {
                val devices = res.data.devices
                _uiState.update { cur ->
                    val currentSid = cur.selectedSessionId
                    val stillOnline = currentSid != null && devices.any { it.sessionId == currentSid }
                    cur.copy(
                        availableDevices = devices,
                        loadingDevices = false,
                        selectedSessionId = if (stillOnline) currentSid else cur.selectedSessionId,
                    )
                }
                ApiResult.Success(devices, res.statusCode)
            }
            is ApiResult.Error -> {
                _uiState.update { it.copy(loadingDevices = false) }
                res
            }
        }
    }

    fun selectDevice(device: TvDeviceInfo) {
        val cleanName = device.deviceName.trim().takeIf { it.isNotEmpty() }
        val cleanSid = device.sessionId.trim().takeIf { it.isNotEmpty() }
        _uiState.update {
            it.copy(
                selectedSessionId = cleanSid,
                selectedDeviceName = cleanName ?: it.selectedDeviceName,
                commandError = null,
            )
        }
        reconcileLiveConnection(forceRestart = true)
        viewModelScope.launch {
            if (cleanName != null) {
                prefs?.setLastTvDeviceName(cleanName)
            }
            fetchSessionInternal()
        }
    }

    private suspend fun fetchDevicesInternal() {
        fetchActiveDevices()
    }

    fun notifyPlaybackStarted() {
        appContext?.let { ctx ->
            val st = _uiState.value
            TvMediaControlController.onPlaybackStarted(
                ctx = ctx,
                sessionId = st.selectedSessionId,
                deviceName = st.selectedDeviceName ?: st.projectorName,
            )
        }
        scheduleResync(delayMs = 900L)
    }

    fun toggleTimeDisplayMode() {
        _uiState.update { it.copy(showRemainingTime = !it.showRemainingTime) }
    }

    fun onScrubChange(positionSeconds: Float) {
        val maxSec = _uiState.value.durationSeconds.toFloat().coerceAtLeast(0f)
        val clamped = positionSeconds.coerceIn(0f, maxSec)
        _uiState.update {
            it.copy(
                isScrubbing = true,
                scrubPositionSeconds = clamped,
            )
        }
    }

    fun onScrubCommit() {
        val state = _uiState.value
        if (!state.isScrubbing) return
        val targetSec = state.scrubPositionSeconds.toDouble().coerceIn(0.0, state.durationSeconds.coerceAtLeast(0.0))
        seekPositionLockUntilMs = SystemClock.elapsedRealtime() + SEEK_LOCK_MS
        _uiState.update {
            it.copy(
                isScrubbing = false,
                interpolatedPositionSeconds = targetSec,
            )
        }
        state.session?.let { cur ->
            syncMediaControlSession(
                cur.copy(
                    positionSeconds = targetSec,
                    positionTicks = WatchPlayerHelpers.msToTicks((targetSec * 1_000.0).toLong()),
                ),
            )
        }
        sendCommand(
            request = TvCommandRequest(
                sessionId = state.session?.sessionId,
                command = "Seek",
                positionSeconds = targetSec,
            ),
            resyncDelayMs = 600L,
        )
    }

    fun togglePlayPause() {
        val state = _uiState.value
        val cur = state.session ?: return
        val optimistic = cur.copy(
            isPaused = !cur.isPaused,
            positionSeconds = state.displayedPositionSeconds,
            positionTicks = WatchPlayerHelpers.msToTicks(state.displayedPositionMs),
        )
        _uiState.update {
            it.copy(session = optimistic)
        }
        syncMediaControlSession(optimistic)
        sendCommand(
            request = TvCommandRequest(
                sessionId = cur.sessionId,
                command = "PlayPause",
            ),
            resyncDelayMs = 450L,
        )
    }

    fun stop() {
        val cur = _uiState.value.session
        val sid = cur?.sessionId
        if (cur != null) {
            syncMediaControlSession(
                cur.copy(
                    isPlaying = false,
                    isPaused = false,
                    positionTicks = 0L,
                    positionSeconds = 0.0,
                    nowPlaying = null,
                ),
            )
        }
        sendCommand(
            request = TvCommandRequest(sessionId = sid, command = "Stop"),
            resyncDelayMs = 500L,
        )
    }

    fun nextTrack() {
        val sid = _uiState.value.session?.sessionId
        sendCommand(
            request = TvCommandRequest(sessionId = sid, command = "NextTrack"),
            resyncDelayMs = 650L,
        )
    }

    fun previousTrack() {
        val sid = _uiState.value.session?.sessionId
        sendCommand(
            request = TvCommandRequest(sessionId = sid, command = "PreviousTrack"),
            resyncDelayMs = 650L,
        )
    }

    fun previousChapter() {
        val state = _uiState.value
        val targetMs = TvRemoteFormatters.previousChapterTargetMs(
            chapters = state.chapters,
            positionMs = state.displayedPositionMs,
        ) ?: return
        seekToPositionMs(targetMs)
    }

    fun nextChapter() {
        val state = _uiState.value
        val targetMs = TvRemoteFormatters.nextChapterTargetMs(
            chapters = state.chapters,
            positionMs = state.displayedPositionMs,
        ) ?: return
        seekToPositionMs(targetMs)
    }

    fun seekToPositionMs(positionMs: Long) {
        val state = _uiState.value
        val dur = state.durationSeconds
        val rawSec = positionMs.coerceAtLeast(0L) / 1_000.0
        val targetSec = if (dur > 0.0) rawSec.coerceIn(0.0, dur) else rawSec
        seekPositionLockUntilMs = SystemClock.elapsedRealtime() + SEEK_LOCK_MS
        _uiState.update {
            it.copy(
                isScrubbing = false,
                interpolatedPositionSeconds = targetSec,
            )
        }
        state.session?.let { cur ->
            syncMediaControlSession(
                cur.copy(
                    positionSeconds = targetSec,
                    positionTicks = WatchPlayerHelpers.msToTicks((targetSec * 1_000.0).toLong()),
                ),
            )
        }
        sendCommand(
            request = TvCommandRequest(
                sessionId = state.session?.sessionId,
                command = "Seek",
                positionSeconds = targetSec,
            ),
            resyncDelayMs = 600L,
        )
    }

    fun seekRelative(deltaSeconds: Double) {
        val state = _uiState.value
        val dur = state.durationSeconds
        val next = (state.displayedPositionSeconds + deltaSeconds).let { raw ->
            if (dur > 0.0) raw.coerceIn(0.0, dur) else raw.coerceAtLeast(0.0)
        }
        seekPositionLockUntilMs = SystemClock.elapsedRealtime() + SEEK_LOCK_MS
        _uiState.update { it.copy(interpolatedPositionSeconds = next) }
        state.session?.let { cur ->
            syncMediaControlSession(
                cur.copy(
                    positionSeconds = next,
                    positionTicks = WatchPlayerHelpers.msToTicks((next * 1_000.0).toLong()),
                ),
            )
        }
        sendCommand(
            request = TvCommandRequest(
                sessionId = state.session?.sessionId,
                command = "SeekRelative",
                deltaSeconds = deltaSeconds,
            ),
            resyncDelayMs = 600L,
            onSuccess = { resp ->
                resp.positionSeconds?.let { serverPos ->
                    _uiState.update { cur ->
                        if (cur.isScrubbing) cur else cur.copy(interpolatedPositionSeconds = serverPos)
                    }
                    _uiState.value.session?.let { cur ->
                        syncMediaControlSession(
                            cur.copy(
                                positionSeconds = serverPos,
                                positionTicks = WatchPlayerHelpers.msToTicks((serverPos * 1_000.0).toLong()),
                            ),
                        )
                    }
                }
            },
        )
    }

    fun setAudioStream(index: Int) {
        val cur = _uiState.value.session ?: return
        _uiState.update { it.copy(session = cur.copy(audioStreamIndex = index)) }
        sendCommand(
            request = TvCommandRequest(
                sessionId = cur.sessionId,
                command = "SetAudioStreamIndex",
                index = index,
            ),
            resyncDelayMs = 550L,
        )
    }

    fun setSubtitleStream(index: Int, reload: Boolean = false) {
        val cur = _uiState.value.session ?: return
        val trackChanged = cur.subtitleStreamIndex != index
        if (trackChanged) {
            subtitleOffsetDebounceJob?.cancel()
            subtitleCuesJob?.cancel()
            subtitleAutoSyncJob?.cancel()
            subtitleSaveJob?.cancel()
            subtitleRestoreJob?.cancel()
        }
        _uiState.update {
            it.copy(
                session = cur.copy(
                    subtitleStreamIndex = index,
                    subtitleOffsetSeconds = if (trackChanged) 0.0 else cur.subtitleOffsetSeconds,
                ),
                subtitleOffsetSeconds = if (trackChanged) 0.0 else it.subtitleOffsetSeconds,
                subtitleOffsetApplying = if (trackChanged) false else it.subtitleOffsetApplying,
                subtitleOffsetError = null,
                subtitleSyncOpen = if (index < 0) false else it.subtitleSyncOpen,
                subtitleAutoSyncBusy = if (trackChanged) false else it.subtitleAutoSyncBusy,
                subtitleSaveBusy = if (trackChanged) false else it.subtitleSaveBusy,
                subtitleRestoreBusy = if (trackChanged) false else it.subtitleRestoreBusy,
                subtitleAutoSyncResultText = if (trackChanged) null else it.subtitleAutoSyncResultText,
                subtitleCuesLoading = if (trackChanged) false else it.subtitleCuesLoading,
                subtitleCues = if (trackChanged) emptyList() else it.subtitleCues,
                subtitleCuesError = if (trackChanged) null else it.subtitleCuesError,
                subtitleHasBackup = if (trackChanged) false else it.subtitleHasBackup,
                subtitleCanWriteFile = if (trackChanged) false else it.subtitleCanWriteFile,
            )
        }
        sendCommand(
            request = TvCommandRequest(
                sessionId = cur.sessionId,
                command = "SetSubtitleStreamIndex",
                index = index,
                reload = if (reload) true else null,
            ),
            resyncDelayMs = if (reload) 900L else 550L,
        )
    }

    fun setPlaybackRate(rate: Float) {
        val state = _uiState.value
        val cur = state.session ?: return
        val clamped = rate.coerceIn(0.25f, 4.0f)
        val optimistic = cur.copy(
            playbackRate = clamped,
            positionSeconds = state.displayedPositionSeconds,
            positionTicks = WatchPlayerHelpers.msToTicks(state.displayedPositionMs),
        )
        _uiState.update { it.copy(session = optimistic) }
        syncMediaControlSession(optimistic)
        sendCommand(
            request = TvCommandRequest(
                sessionId = cur.sessionId,
                command = "SetPlaybackRate",
                playbackRate = clamped,
            ),
            resyncDelayMs = 500L,
        )
    }

    fun volumeUp() {
        val sid = _uiState.value.session?.sessionId
        sendCommand(
            request = TvCommandRequest(sessionId = sid, command = "VolumeUp"),
            resyncDelayMs = VOLUME_RESYNC_DELAY_MS,
        )
    }

    fun volumeDown() {
        val sid = _uiState.value.session?.sessionId
        sendCommand(
            request = TvCommandRequest(sessionId = sid, command = "VolumeDown"),
            resyncDelayMs = VOLUME_RESYNC_DELAY_MS,
        )
    }

    fun toggleMute() {
        val cur = _uiState.value.session
        if (cur != null) {
            _uiState.update { it.copy(session = cur.copy(isMuted = !cur.isMuted)) }
        }
        sendCommand(
            request = TvCommandRequest(sessionId = cur?.sessionId, command = "ToggleMute"),
            resyncDelayMs = VOLUME_RESYNC_DELAY_MS,
        )
    }

    fun adjustSubtitleOffset(deltaSeconds: Double) {
        val st = _uiState.value
        val curSession = st.session ?: return
        val itemId = curSession.nowPlaying?.itemId?.trim().orEmpty()
        if (itemId.isEmpty()) return
        val nextOffset = TvRemoteFormatters.stepSubtitleOffset(st.subtitleOffsetSeconds, deltaSeconds)
        scheduleSubtitleOffsetApply(itemId = itemId, targetOffsetSeconds = nextOffset, debounceMs = SUBTITLE_OFFSET_DEBOUNCE_MS)
    }

    fun resetSubtitleOffset() {
        val st = _uiState.value
        val curSession = st.session ?: return
        val itemId = curSession.nowPlaying?.itemId?.trim().orEmpty()
        if (itemId.isEmpty()) return
        scheduleSubtitleOffsetApply(itemId = itemId, targetOffsetSeconds = 0.0, debounceMs = 150L)
    }

    fun openSubtitleSync() {
        val st = _uiState.value
        val curSession = st.session ?: return
        val itemId = curSession.nowPlaying?.itemId?.trim().orEmpty()
        val subIdx = curSession.subtitleStreamIndex
        if (watchPlayerRepository == null || itemId.isEmpty() || subIdx == null || subIdx < 0) return
        val activeTrack = curSession.subtitleTracks.firstOrNull { it.index == subIdx }
        _uiState.update {
            it.copy(
                subtitleSearchOpen = false,
                subtitleSyncOpen = true,
                subtitleOffsetError = null,
                subtitleCanWriteFile = activeTrack?.isExternal == true,
            )
        }
        refreshSubtitleCues()
    }

    fun closeSubtitleSync() {
        subtitleCuesJob?.cancel()
        _uiState.update {
            it.copy(
                subtitleSyncOpen = false,
                subtitleCuesLoading = false,
            )
        }
    }

    fun refreshSubtitleCues() {
        val repo = watchPlayerRepository ?: return
        val st = _uiState.value
        val curSession = st.session ?: return
        val itemId = curSession.nowPlaying?.itemId?.trim().orEmpty()
        val subIdx = curSession.subtitleStreamIndex
        if (itemId.isEmpty() || subIdx == null || subIdx < 0) return

        val offsetMs = (st.subtitleOffsetSeconds * 1_000.0).roundToLong()
        val queryPosMs = (st.displayedPositionMs - offsetMs).coerceAtLeast(0L)

        subtitleCuesJob?.cancel()
        _uiState.update {
            it.copy(
                subtitleCuesLoading = true,
                subtitleCuesError = null,
            )
        }
        subtitleCuesJob = viewModelScope.launch {
            when (
                val res = repo.getSubtitleCues(
                    itemId = itemId,
                    subtitleIndex = subIdx,
                    positionMs = queryPosMs,
                    windowMs = 20_000L,
                )
            ) {
                is ApiResult.Success -> {
                    val data = res.data
                    _uiState.update { cur ->
                        if (cur.session?.nowPlaying?.itemId?.trim() != itemId ||
                            cur.session?.subtitleStreamIndex != subIdx
                        ) {
                            return@update cur
                        }
                        cur.copy(
                            subtitleCuesLoading = false,
                            subtitleCuesError = null,
                            subtitleCues = data.cues,
                            subtitleCanWriteFile = data.canShiftFile ?: data.canWrite,
                            subtitleHasBackup = data.hasBackup,
                        )
                    }
                }
                is ApiResult.Error -> {
                    _uiState.update { cur ->
                        if (cur.session?.nowPlaying?.itemId?.trim() != itemId ||
                            cur.session?.subtitleStreamIndex != subIdx
                        ) {
                            return@update cur
                        }
                        cur.copy(
                            subtitleCuesLoading = false,
                            subtitleCuesError = res.message,
                        )
                    }
                }
            }
        }
    }

    fun applyHeardItNowCue(cue: WatchSubtitleCue) {
        val st = _uiState.value
        val curSession = st.session ?: return
        val itemId = curSession.nowPlaying?.itemId?.trim().orEmpty()
        if (itemId.isEmpty()) return
        val targetOffsetSec = TvRemoteFormatters.computeHeardItNowOffsetSeconds(
            currentPlaybackMs = st.displayedPositionMs,
            cueStartMs = cue.startMs,
        )
        scheduleSubtitleOffsetApply(
            itemId = itemId,
            targetOffsetSeconds = targetOffsetSec,
            debounceMs = 0L,
        )
    }

    fun autoSyncSubtitle() {
        val repo = watchPlayerRepository ?: return
        val st = _uiState.value
        val curSession = st.session ?: return
        val itemId = curSession.nowPlaying?.itemId?.trim().orEmpty()
        val subIdx = curSession.subtitleStreamIndex
        if (itemId.isEmpty() || subIdx == null || subIdx < 0) return
        if (st.subtitleAutoSyncBusy || st.subtitleSaveBusy || st.subtitleRestoreBusy) return

        subtitleOffsetDebounceJob?.cancel()
        subtitleAutoSyncJob?.cancel()
        _uiState.update {
            it.copy(
                subtitleAutoSyncBusy = true,
                subtitleAutoSyncResultText = null,
                subtitleOffsetError = null,
            )
        }
        subtitleAutoSyncJob = viewModelScope.launch {
            when (
                val res = repo.autoSyncSubtitle(
                    itemId = itemId,
                    subtitleIndex = subIdx,
                    reloadTv = true,
                    sessionId = curSession.sessionId ?: st.selectedSessionId,
                    deviceName = st.selectedDeviceName,
                )
            ) {
                is ApiResult.Success -> {
                    val data = res.data
                    repo.clearPlaybackCache()
                    val latestCheck = _uiState.value.session
                    if (latestCheck?.nowPlaying?.itemId?.trim() != itemId ||
                        latestCheck.subtitleStreamIndex != subIdx
                    ) {
                        _uiState.update { cur -> cur.copy(subtitleAutoSyncBusy = false) }
                        return@launch
                    }
                    if (data.tvSubtitleTracks.isNotEmpty()) {
                        pinnedDownloadedTracks = null
                    }
                    val offsetLabel = WatchPlayerHelpers.formatSubtitleOffsetShort(data.offsetMs)
                    val reloadedNote = if (data.tvReloaded) "Projector reloaded" else "Backup saved"
                    val summary = "Synced $offsetLabel · $reloadedNote"
                    _uiState.update { cur ->
                        if (cur.session?.nowPlaying?.itemId?.trim() != itemId ||
                            cur.session?.subtitleStreamIndex != subIdx
                        ) {
                            return@update cur.copy(subtitleAutoSyncBusy = false)
                        }
                        val updatedSession = cur.session?.let { s ->
                            s.copy(
                                subtitleOffsetSeconds = 0.0,
                                subtitleStreamIndex = if (data.subtitleIndex >= 0) data.subtitleIndex else s.subtitleStreamIndex,
                                subtitleTracks = if (data.tvSubtitleTracks.isNotEmpty()) {
                                    data.tvSubtitleTracks
                                } else {
                                    s.subtitleTracks
                                },
                            )
                        }
                        cur.copy(
                            session = updatedSession,
                            subtitleOffsetSeconds = 0.0,
                            subtitleAutoSyncBusy = false,
                            subtitleAutoSyncResultText = summary,
                            subtitleHasBackup = data.hasBackup,
                            subtitleOffsetError = null,
                        )
                    }
                    scheduleResync(delayMs = 900L)
                    refreshSubtitleCues()
                }
                is ApiResult.Error -> {
                    _uiState.update { cur ->
                        if (cur.session?.nowPlaying?.itemId?.trim() != itemId ||
                            cur.session?.subtitleStreamIndex != subIdx
                        ) {
                            return@update cur.copy(subtitleAutoSyncBusy = false)
                        }
                        cur.copy(
                            subtitleAutoSyncBusy = false,
                            subtitleOffsetError = res.message,
                        )
                    }
                }
            }
        }
    }

    fun saveSubtitleOffsetToFile() {
        val repo = watchPlayerRepository ?: return
        val st = _uiState.value
        val curSession = st.session ?: return
        val itemId = curSession.nowPlaying?.itemId?.trim().orEmpty()
        val subIdx = curSession.subtitleStreamIndex
        val offsetMs = (st.subtitleOffsetSeconds * 1_000.0).roundToLong()
        if (itemId.isEmpty() || subIdx == null || subIdx < 0 || offsetMs == 0L) return
        if (st.subtitleAutoSyncBusy || st.subtitleSaveBusy || st.subtitleRestoreBusy) return

        subtitleOffsetDebounceJob?.cancel()
        subtitleSaveJob?.cancel()
        _uiState.update {
            it.copy(
                subtitleSaveBusy = true,
                subtitleOffsetError = null,
            )
        }
        subtitleSaveJob = viewModelScope.launch {
            when (
                val res = repo.shiftSubtitleFile(
                    itemId = itemId,
                    subtitleIndex = subIdx,
                    offsetMs = offsetMs,
                    reloadTv = true,
                    sessionId = curSession.sessionId ?: st.selectedSessionId,
                    deviceName = st.selectedDeviceName,
                )
            ) {
                is ApiResult.Success -> {
                    val data = res.data
                    repo.clearPlaybackCache()
                    val latestCheck = _uiState.value.session
                    if (latestCheck?.nowPlaying?.itemId?.trim() != itemId ||
                        latestCheck.subtitleStreamIndex != subIdx
                    ) {
                        _uiState.update { cur -> cur.copy(subtitleSaveBusy = false) }
                        return@launch
                    }
                    if (data.tvSubtitleTracks.isNotEmpty()) {
                        pinnedDownloadedTracks = null
                    }
                    val offsetLabel = WatchPlayerHelpers.formatSubtitleOffsetShort(data.offsetMs)
                    val reloadedNote = if (data.tvReloaded) "Projector reloaded" else "Saved to .srt"
                    _uiState.update { cur ->
                        if (cur.session?.nowPlaying?.itemId?.trim() != itemId ||
                            cur.session?.subtitleStreamIndex != subIdx
                        ) {
                            return@update cur.copy(subtitleSaveBusy = false)
                        }
                        val updatedSession = cur.session?.let { s ->
                            s.copy(
                                subtitleOffsetSeconds = 0.0,
                                subtitleStreamIndex = if (data.subtitleIndex >= 0) data.subtitleIndex else s.subtitleStreamIndex,
                                subtitleTracks = if (data.tvSubtitleTracks.isNotEmpty()) {
                                    data.tvSubtitleTracks
                                } else {
                                    s.subtitleTracks
                                },
                            )
                        }
                        cur.copy(
                            session = updatedSession,
                            subtitleOffsetSeconds = 0.0,
                            subtitleSaveBusy = false,
                            subtitleAutoSyncResultText = "Saved $offsetLabel to .srt · $reloadedNote",
                            subtitleHasBackup = data.hasBackup,
                            subtitleOffsetError = null,
                        )
                    }
                    scheduleResync(delayMs = 900L)
                    refreshSubtitleCues()
                }
                is ApiResult.Error -> {
                    _uiState.update { cur ->
                        if (cur.session?.nowPlaying?.itemId?.trim() != itemId ||
                            cur.session?.subtitleStreamIndex != subIdx
                        ) {
                            return@update cur.copy(subtitleSaveBusy = false)
                        }
                        cur.copy(
                            subtitleSaveBusy = false,
                            subtitleOffsetError = res.message,
                        )
                    }
                }
            }
        }
    }

    fun restoreSubtitleBackup() {
        val repo = watchPlayerRepository ?: return
        val st = _uiState.value
        val curSession = st.session ?: return
        val itemId = curSession.nowPlaying?.itemId?.trim().orEmpty()
        val subIdx = curSession.subtitleStreamIndex
        if (itemId.isEmpty() || subIdx == null || subIdx < 0) return
        if (st.subtitleAutoSyncBusy || st.subtitleSaveBusy || st.subtitleRestoreBusy) return

        subtitleOffsetDebounceJob?.cancel()
        subtitleRestoreJob?.cancel()
        _uiState.update {
            it.copy(
                subtitleRestoreBusy = true,
                subtitleOffsetError = null,
            )
        }
        subtitleRestoreJob = viewModelScope.launch {
            when (
                val res = repo.restoreSubtitleFile(
                    itemId = itemId,
                    subtitleIndex = subIdx,
                    reloadTv = true,
                    sessionId = curSession.sessionId ?: st.selectedSessionId,
                    deviceName = st.selectedDeviceName,
                )
            ) {
                is ApiResult.Success -> {
                    val data = res.data
                    repo.clearPlaybackCache()
                    val latestCheck = _uiState.value.session
                    if (latestCheck?.nowPlaying?.itemId?.trim() != itemId ||
                        latestCheck.subtitleStreamIndex != subIdx
                    ) {
                        _uiState.update { cur -> cur.copy(subtitleRestoreBusy = false) }
                        return@launch
                    }
                    if (data.tvSubtitleTracks.isNotEmpty()) {
                        pinnedDownloadedTracks = null
                    }
                    val reloadedNote = if (data.tvReloaded) "Projector reloaded" else "Original restored"
                    _uiState.update { cur ->
                        if (cur.session?.nowPlaying?.itemId?.trim() != itemId ||
                            cur.session?.subtitleStreamIndex != subIdx
                        ) {
                            return@update cur.copy(subtitleRestoreBusy = false)
                        }
                        val updatedSession = cur.session?.let { s ->
                            s.copy(
                                subtitleOffsetSeconds = 0.0,
                                subtitleStreamIndex = if (data.subtitleIndex >= 0) data.subtitleIndex else s.subtitleStreamIndex,
                                subtitleTracks = if (data.tvSubtitleTracks.isNotEmpty()) {
                                    data.tvSubtitleTracks
                                } else {
                                    s.subtitleTracks
                                },
                            )
                        }
                        cur.copy(
                            session = updatedSession,
                            subtitleOffsetSeconds = 0.0,
                            subtitleRestoreBusy = false,
                            subtitleAutoSyncResultText = "Restored original (.orig) · $reloadedNote",
                            subtitleHasBackup = data.hasBackup,
                            subtitleOffsetError = null,
                        )
                    }
                    scheduleResync(delayMs = 900L)
                    refreshSubtitleCues()
                }
                is ApiResult.Error -> {
                    _uiState.update { cur ->
                        if (cur.session?.nowPlaying?.itemId?.trim() != itemId ||
                            cur.session?.subtitleStreamIndex != subIdx
                        ) {
                            return@update cur.copy(subtitleRestoreBusy = false)
                        }
                        cur.copy(
                            subtitleRestoreBusy = false,
                            subtitleOffsetError = res.message,
                        )
                    }
                }
            }
        }
    }

    private fun scheduleSubtitleOffsetApply(
        itemId: String,
        targetOffsetSeconds: Double,
        debounceMs: Long,
    ) {
        subtitleOffsetDebounceJob?.cancel()
        _uiState.update {
            it.copy(
                subtitleOffsetSeconds = targetOffsetSeconds,
                subtitleOffsetError = null,
            )
        }
        subtitleOffsetDebounceJob = viewModelScope.launch {
            delay(debounceMs)
            val latestState = _uiState.value
            val latestSession = latestState.session ?: return@launch
            if (latestSession.nowPlaying?.itemId?.trim() != itemId) return@launch

            val reqSubIdx = latestSession.subtitleStreamIndex
            _uiState.update { it.copy(subtitleOffsetApplying = true, subtitleOffsetError = null) }
            val req = TvSubtitleOffsetRequest(
                itemId = itemId,
                sessionId = latestSession.sessionId ?: latestState.selectedSessionId,
                deviceName = latestState.selectedDeviceName,
                subtitleStreamIndex = reqSubIdx,
                offsetSeconds = targetOffsetSeconds,
            )
            when (val res = repository.setSubtitleOffset(req)) {
                is ApiResult.Success -> {
                    val data = res.data
                    val curCheck = _uiState.value.session
                    if (curCheck?.nowPlaying?.itemId?.trim() != itemId ||
                        curCheck.subtitleStreamIndex != reqSubIdx
                    ) {
                        _uiState.update { cur -> cur.copy(subtitleOffsetApplying = false) }
                        return@launch
                    }
                    // Server returned authoritative tracks (with `.offset.srt` added or removed on reset)
                    if (data.subtitleTracks.isNotEmpty()) {
                        pinnedDownloadedTracks = null
                    }
                    _uiState.update { cur ->
                        if (cur.session?.nowPlaying?.itemId?.trim() != itemId ||
                            cur.session?.subtitleStreamIndex != reqSubIdx
                        ) {
                            return@update cur.copy(subtitleOffsetApplying = false)
                        }
                        val updatedSession = cur.session?.let { s ->
                            s.copy(
                                subtitleOffsetSeconds = data.offsetSeconds,
                                subtitleStreamIndex = data.subtitleStreamIndex ?: s.subtitleStreamIndex,
                                subtitleTracks = if (data.subtitleTracks.isNotEmpty()) {
                                    data.subtitleTracks
                                } else {
                                    s.subtitleTracks
                                },
                            )
                        }
                        cur.copy(
                            session = updatedSession,
                            subtitleOffsetSeconds = data.offsetSeconds,
                            subtitleOffsetApplying = false,
                            subtitleOffsetError = null,
                        )
                    }
                    scheduleResync(delayMs = 900L)
                }
                is ApiResult.Error -> {
                    _uiState.update { cur ->
                        if (cur.session?.nowPlaying?.itemId?.trim() != itemId ||
                            cur.session?.subtitleStreamIndex != reqSubIdx
                        ) {
                            return@update cur.copy(subtitleOffsetApplying = false)
                        }
                        cur.copy(
                            subtitleOffsetApplying = false,
                            subtitleOffsetError = res.message,
                        )
                    }
                }
            }
        }
    }

    fun openSubtitleSearch(language: String = _uiState.value.subtitleSearchLanguage) {
        val repo = watchPlayerRepository ?: return
        val st = _uiState.value
        val curSession = st.session ?: return
        val itemId = curSession.nowPlaying?.itemId?.trim().orEmpty()
        if (itemId.isEmpty()) return
        val lang = language.trim().lowercase().ifBlank { "eng" }
        subtitleSearchJob?.cancel()
        _uiState.update {
            it.copy(
                subtitleSyncOpen = false,
                subtitleSearchOpen = true,
                subtitleSearchLanguage = lang,
                subtitleSearchLoading = true,
                subtitleSearchError = null,
            )
        }
        subtitleSearchJob = viewModelScope.launch {
            when (val res = repo.searchRemoteSubtitles(itemId, lang)) {
                is ApiResult.Success -> {
                    val latestSession = _uiState.value.session
                    val playingFileName = res.data.mediaFileName?.takeIf { it.isNotBlank() }
                        ?: latestSession?.nowPlaying?.fileName?.takeIf { it.isNotBlank() }
                        ?: latestSession?.nowPlaying?.name
                    val activeSubTrack = latestSession?.subtitleStreamIndex?.takeIf { it >= 0 }?.let { idx ->
                        latestSession.subtitleTracks.firstOrNull { it.index == idx }
                    }
                    val preferHi = if (activeSubTrack != null) {
                        TvRemoteFormatters.isTrackHearingImpaired(activeSubTrack)
                    } else {
                        false
                    }
                    val ranked = TvRemoteFormatters.rankRemoteSubtitles(
                        results = res.data.results,
                        playingFileName = playingFileName,
                        preferHearingImpaired = preferHi,
                    )
                    _uiState.update {
                        it.copy(
                            subtitleSearchLoading = false,
                            subtitleSearchError = null,
                            subtitleSearchResults = ranked,
                            subtitleSearchMediaFileName = playingFileName,
                        )
                    }
                }
                is ApiResult.Error -> {
                    _uiState.update {
                        it.copy(
                            subtitleSearchLoading = false,
                            subtitleSearchError = res.message,
                        )
                    }
                }
            }
        }
    }

    fun closeSubtitleSearch() {
        subtitleSearchJob?.cancel()
        _uiState.update {
            it.copy(
                subtitleSearchOpen = false,
                subtitleSearchLoading = false,
                subtitleSearchError = null,
            )
        }
    }

    fun downloadRemoteSubtitle(
        sub: WatchRemoteSubtitle,
        onCompleted: () -> Unit = {},
    ) {
        val repo = watchPlayerRepository ?: return
        val st = _uiState.value
        val curSession = st.session ?: return
        val itemId = curSession.nowPlaying?.itemId?.trim().orEmpty()
        if (itemId.isEmpty() || sub.id.isBlank() || st.downloadingSubtitleId != null) return

        val previousTracks = curSession.subtitleTracks
        viewModelScope.launch {
            _uiState.update { it.copy(downloadingSubtitleId = sub.id, subtitleSearchError = null) }
            when (val res = repo.downloadRemoteSubtitle(itemId, sub.id)) {
                is ApiResult.Success -> {
                    repo.clearPlaybackCache()
                    val refreshedTracks = res.data.subtitleTracks.map { tr ->
                        TvSubtitleTrack(
                            index = tr.index,
                            displayTitle = tr.displayTitle.ifBlank {
                                tr.language.uppercase().ifBlank { "Subtitle ${tr.index}" }
                            },
                            language = tr.language.takeIf { it.isNotBlank() },
                            codec = tr.codec.takeIf { it.isNotBlank() },
                            isExternal = tr.isExternal,
                            isDefault = tr.isDefault,
                        )
                    }
                    val mergedTracks = TvRemoteFormatters.mergeSubtitleTracks(
                        existingTracks = previousTracks,
                        refreshedTracks = refreshedTracks,
                    )
                    val pickedIdx = res.data.addedTrackIndex
                        ?: TvRemoteFormatters.pickDownloadedSubtitleIndex(
                            previousTracks = previousTracks,
                            updatedTracks = mergedTracks,
                        )
                    if (mergedTracks.isNotEmpty()) {
                        pinnedDownloadedTracks = PinnedSubtitleTracks(
                            itemId = itemId,
                            tracks = mergedTracks,
                            pinnedAtElapsedMs = SystemClock.elapsedRealtime(),
                        )
                    }
                    subtitleOffsetDebounceJob?.cancel()
                    subtitleCuesJob?.cancel()
                    subtitleAutoSyncJob?.cancel()
                    subtitleSaveJob?.cancel()
                    subtitleRestoreJob?.cancel()
                    _uiState.update { cur ->
                        if (cur.session?.nowPlaying?.itemId?.trim() != itemId) {
                            return@update cur.copy(downloadingSubtitleId = null)
                        }
                        val nextSession = cur.session?.let { s ->
                            s.copy(
                                subtitleTracks = mergedTracks,
                                subtitleStreamIndex = pickedIdx ?: s.subtitleStreamIndex,
                                subtitleOffsetSeconds = 0.0,
                            )
                        }
                        cur.copy(
                            session = nextSession,
                            downloadingSubtitleId = null,
                            subtitleSearchOpen = false,
                            subtitleSearchError = null,
                            newlyDownloadedSubtitleIndex = pickedIdx,
                            subtitleOffsetSeconds = 0.0,
                            subtitleOffsetApplying = false,
                            subtitleOffsetError = null,
                            subtitleHasBackup = false,
                            subtitleAutoSyncResultText = null,
                            subtitleCues = emptyList(),
                        )
                    }
                    // Server already pushes SetSubtitleStreamIndex(Reload=true, Version=...) to active TV sessions
                    scheduleResync(delayMs = 900L)
                    onCompleted()
                }
                is ApiResult.Error -> {
                    _uiState.update {
                        it.copy(
                            downloadingSubtitleId = null,
                            subtitleSearchError = res.message,
                        )
                    }
                }
            }
        }
    }

    private fun sendCommand(
        request: TvCommandRequest,
        resyncDelayMs: Long = 500L,
        onSuccess: ((TvCommandResponse) -> Unit)? = null,
    ) {
        clearCommandErrorJob?.cancel()
        val effectiveReq = if (request.deviceName.isNullOrBlank() && !_uiState.value.selectedDeviceName.isNullOrBlank()) {
            request.copy(
                sessionId = request.sessionId ?: _uiState.value.selectedSessionId,
                deviceName = _uiState.value.selectedDeviceName,
            )
        } else {
            request.copy(sessionId = request.sessionId ?: _uiState.value.selectedSessionId)
        }
        viewModelScope.launch {
            _uiState.update { it.copy(commandBusy = true, commandError = null) }
            when (val res = repository.sendCommand(effectiveReq)) {
                is ApiResult.Success -> {
                    _uiState.update { it.copy(commandBusy = false, commandError = null) }
                    onSuccess?.invoke(res.data)
                    scheduleResync(resyncDelayMs)
                }
                is ApiResult.Error -> {
                    _uiState.update { it.copy(commandBusy = false, commandError = res.message) }
                    scheduleResync(resyncDelayMs)
                    clearCommandErrorJob = viewModelScope.launch {
                        delay(4_500L)
                        _uiState.update { it.copy(commandError = null) }
                    }
                }
            }
        }
    }

    private fun scheduleResync(delayMs: Long) {
        resyncJob?.cancel()
        resyncJob = viewModelScope.launch {
            delay(delayMs)
            fetchSessionInternal()
        }
    }

    private suspend fun fetchSyncPlayGroupsInternal() {
        val repo = watchPlayerRepository ?: return
        when (val res = repo.getSyncPlayGroups()) {
            is ApiResult.Success -> {
                _uiState.update { it.copy(syncPlayGroups = res.data.groups) }
            }
            is ApiResult.Error -> Unit
        }
    }

    private fun reconcileSyncPlayPoll(active: Boolean) {
        val repo = watchPlayerRepository
        if (!active || repo == null) {
            syncPlayPollJob?.cancel()
            syncPlayPollJob = null
            return
        }
        if (syncPlayPollJob?.isActive == true) return
        syncPlayPollJob = viewModelScope.launch {
            repo.streamSyncPlayGroups()
                .catch { /* shared SSE reconnects automatically */ }
                .collect { groups ->
                    if (!fullScreenActive && miniBarOwners.isEmpty()) return@collect
                    _uiState.update { it.copy(syncPlayGroups = groups) }
                }
        }
    }

    private fun reconcileLiveConnection(forceRestart: Boolean) {
        val active = fullScreenActive || miniBarOwners.isNotEmpty()
        TvMediaControlController.setViewModelStreamActive(active)
        reconcileSyncPlayPoll(active)
        if (!active) {
            streamJob?.cancel()
            streamJob = null
            activeStreamTarget = null
            tickJob?.cancel()
            tickJob = null
            resyncJob?.cancel()
            resyncJob = null
            subtitleSearchJob?.cancel()
            subtitleSearchJob = null
            _uiState.update { it.copy(liveConnected = false) }
            return
        }

        val cur = _uiState.value
        val desiredTarget = cur.selectedSessionId?.takeIf { it.isNotBlank() } to
            cur.selectedDeviceName?.takeIf { it.isNotBlank() }

        if (forceRestart || streamJob?.isActive != true || activeStreamTarget != desiredTarget) {
            streamJob?.cancel()
            activeStreamTarget = desiredTarget
            streamJob = viewModelScope.launch {
                repository.streamSession(
                    sessionId = desiredTarget.first,
                    deviceName = desiredTarget.second,
                ).catch { err ->
                    _uiState.update { st ->
                        st.copy(
                            liveConnected = false,
                            loaded = true,
                            error = st.error ?: err.message,
                        )
                    }
                }.collect { msg ->
                    when (msg) {
                        is TvStreamMessage.Connected -> {
                            _uiState.update { it.copy(liveConnected = true) }
                        }
                        is TvStreamMessage.SessionUpdate -> {
                            applySessionPayload(
                                data = msg.event.session,
                                devices = msg.event.devices,
                            )
                        }
                        is TvStreamMessage.ProjectorRemoteUpdate -> {
                            val st = msg.status
                            _uiState.update { cur ->
                                val derivedPower = when {
                                    st.isOn == true -> ProjectorPowerStatus.ON
                                    st.isOn == false && st.connected -> ProjectorPowerStatus.ASLEEP
                                    else -> cur.projectorPowerState
                                }
                                cur.copy(
                                    projectorRemoteStatus = st,
                                    projectorRemoteLoading = false,
                                    projectorPowerState = if (cur.projectorPowerBusy) cur.projectorPowerState else derivedPower,
                                )
                            }
                        }
                        is TvStreamMessage.ServerError -> {
                            _uiState.update { st ->
                                st.copy(
                                    loaded = true,
                                    error = msg.message,
                                )
                            }
                        }
                        is TvStreamMessage.Reconnecting -> {
                            _uiState.update { it.copy(liveConnected = false) }
                            if (msg.attempt == 1 && msg.error?.contains("404") == true) {
                                fetchSessionInternal()
                            }
                        }
                    }
                }
            }
        }

        reconcileTickJob()
    }

    private fun reconcileTickJob() {
        val st = _uiState.value
        val active = fullScreenActive || miniBarOwners.isNotEmpty()
        val needsTick = active && (fullScreenActive || (st.isPlaying && !st.isPaused))
        if (!needsTick) {
            tickJob?.cancel()
            tickJob = null
            return
        }
        val playingMode = st.isPlaying && !st.isPaused && !st.isScrubbing
        if (tickJob?.isActive == true && tickJobPlayingMode == playingMode) return
        tickJob?.cancel()
        tickJobPlayingMode = playingMode
        tickJob = viewModelScope.launch {
            while (isActive) {
                val snap = _uiState.value
                val playingNow = snap.isPlaying && !snap.isPaused && !snap.isScrubbing
                val sleepMs = if (playingNow) {
                    LOCAL_TICK_MS
                } else {
                    val now = System.currentTimeMillis()
                    (15_000L - (now % 15_000L)).coerceIn(250L, 15_000L)
                }
                delay(sleepMs)
                val cur = _uiState.value
                val playingUnpaused = cur.isPlaying && !cur.isPaused
                if (!fullScreenActive && !playingUnpaused) {
                    tickJob = null
                    return@launch
                }
                val nowEpoch = System.currentTimeMillis()
                if (!playingUnpaused || cur.isScrubbing) {
                    // Only refresh Ends-at clock on TvRemoteScreen when the 15s display bucket advances
                    if (fullScreenActive && (nowEpoch / 15_000L) != (cur.clockEpochMs / 15_000L)) {
                        _uiState.update { it.copy(clockEpochMs = nowEpoch) }
                    }
                } else {
                    _uiState.update { s ->
                        if (!s.isPlaying || s.isPaused || s.isScrubbing) {
                            s
                        } else {
                            val dur = s.durationSeconds
                            val step = s.effectivePlaybackRate.toDouble()
                            val next = (s.interpolatedPositionSeconds + step).let { v ->
                                if (dur > 0.0) v.coerceAtMost(dur) else v
                            }
                            s.copy(
                                interpolatedPositionSeconds = next,
                                clockEpochMs = nowEpoch,
                            )
                        }
                    }
                }
            }
        }
    }

    private fun applySessionPayload(
        data: TvSessionResponse,
        devices: List<TvDeviceInfo>? = null,
        fromMediaService: Boolean = false,
    ) {
        val nowMs = SystemClock.elapsedRealtime()
        val nowEpoch = System.currentTimeMillis()
        val resolvedTp = data.trickplay?.takeIf {
            it.thumbnailCount > 0 && it.tileUrlTemplate.isNotBlank()
        }?.let { tp ->
            tp.copy(tileUrlTemplate = repository.resolveTailscaleUrl(tp.tileUrlTemplate))
        }

        _uiState.update { cur ->
            val prevItemId = cur.session?.nowPlaying?.itemId
            val nextItemId = data.nowPlaying?.itemId
            val itemChanged = prevItemId != nextItemId
            if (itemChanged) {
                pinnedDownloadedTracks = null
                subtitleOffsetDebounceJob?.cancel()
                subtitleCuesJob?.cancel()
                subtitleAutoSyncJob?.cancel()
                subtitleSaveJob?.cancel()
                subtitleRestoreJob?.cancel()
            }

            val pinned = pinnedDownloadedTracks
            val pinnedFresh = pinned != null && (nowMs - pinned.pinnedAtElapsedMs) <= PINNED_TRACKS_TTL_MS
            if (pinned != null && !pinnedFresh) {
                pinnedDownloadedTracks = null
            }
            val effectiveSession = if (!itemChanged && pinnedFresh && pinned != null && pinned.itemId == nextItemId) {
                val merged = TvRemoteFormatters.mergeSubtitleTracks(
                    existingTracks = pinned.tracks,
                    refreshedTracks = data.subtitleTracks,
                )
                // Once server session already contains every pinned track, drop local pin
                val serverIds = data.subtitleTracks.map { it.index }.toSet()
                if (pinned.tracks.all { it.index in serverIds }) {
                    pinnedDownloadedTracks = null
                }
                data.copy(subtitleTracks = merged)
            } else {
                data
            }

            val keepLocalPos = !itemChanged && (cur.isScrubbing || nowMs < seekPositionLockUntilMs)
            val nextPos = when {
                !effectiveSession.connected || !effectiveSession.isPlaying -> 0.0
                keepLocalPos -> cur.interpolatedPositionSeconds
                else -> effectiveSession.positionSeconds.coerceAtLeast(0.0)
            }
            val keepLocalOffset = !itemChanged && (cur.subtitleOffsetApplying || subtitleOffsetDebounceJob?.isActive == true)
            val nextOffset = if (keepLocalOffset) cur.subtitleOffsetSeconds else effectiveSession.subtitleOffsetSeconds

            cur.copy(
                session = effectiveSession,
                availableDevices = devices ?: cur.availableDevices,
                selectedSessionId = if (effectiveSession.connected && !effectiveSession.sessionId.isNullOrBlank()) {
                    effectiveSession.sessionId
                } else {
                    cur.selectedSessionId
                },
                loaded = true,
                error = null,
                interpolatedPositionSeconds = nextPos,
                clockEpochMs = nowEpoch,
                resolvedTrickplay = resolvedTp,
                subtitleSearchOpen = if (itemChanged) false else cur.subtitleSearchOpen,
                subtitleSearchResults = if (itemChanged) emptyList() else cur.subtitleSearchResults,
                subtitleSearchError = if (itemChanged) null else cur.subtitleSearchError,
                subtitleSearchMediaFileName = if (itemChanged) null else cur.subtitleSearchMediaFileName,
                downloadingSubtitleId = if (itemChanged) null else cur.downloadingSubtitleId,
                newlyDownloadedSubtitleIndex = if (itemChanged) null else cur.newlyDownloadedSubtitleIndex,
                subtitleOffsetSeconds = nextOffset,
                subtitleOffsetApplying = if (itemChanged) false else cur.subtitleOffsetApplying,
                subtitleOffsetError = if (itemChanged) null else cur.subtitleOffsetError,
                subtitleSyncOpen = if (itemChanged) false else cur.subtitleSyncOpen,
                subtitleAutoSyncBusy = if (itemChanged) false else cur.subtitleAutoSyncBusy,
                subtitleAutoSyncResultText = if (itemChanged) null else cur.subtitleAutoSyncResultText,
                subtitleSaveBusy = if (itemChanged) false else cur.subtitleSaveBusy,
                subtitleRestoreBusy = if (itemChanged) false else cur.subtitleRestoreBusy,
                subtitleHasBackup = if (itemChanged) false else cur.subtitleHasBackup,
                subtitleCanWriteFile = if (itemChanged) false else cur.subtitleCanWriteFile,
                subtitleCuesLoading = if (itemChanged) false else cur.subtitleCuesLoading,
                subtitleCuesError = if (itemChanged) null else cur.subtitleCuesError,
                subtitleCues = if (itemChanged) emptyList() else cur.subtitleCues,
            )
        }
        if (!fromMediaService) {
            _uiState.value.session?.let { latest ->
                syncMediaControlSession(latest)
            }
        }
        reconcileTickJob()
    }

    private fun syncMediaControlSession(session: TvSessionResponse) {
        val ctx = appContext ?: return
        val cur = _uiState.value
        TvMediaControlController.syncFromViewModel(
            ctx = ctx,
            session = session,
            selectedSessionId = cur.selectedSessionId,
            selectedDeviceName = cur.selectedDeviceName,
        )
    }

    private suspend fun fetchSessionInternal() {
        val targetState = _uiState.value
        val reqSid = targetState.selectedSessionId?.takeIf { it.isNotBlank() }
        val reqName = targetState.selectedDeviceName?.takeIf { it.isNotBlank() }
        when (val res = repository.getSession(sessionId = reqSid, deviceName = reqName)) {
            is ApiResult.Success -> {
                applySessionPayload(res.data)
            }
            is ApiResult.Error -> {
                _uiState.update { cur ->
                    cur.copy(
                        loaded = true,
                        error = res.message,
                    )
                }
            }
        }
    }

    override fun onCleared() {
        TvMediaControlController.setViewModelStreamActive(false)
        streamJob?.cancel()
        tickJob?.cancel()
        resyncJob?.cancel()
        clearCommandErrorJob?.cancel()
        subtitleSearchJob?.cancel()
        subtitleOffsetDebounceJob?.cancel()
        subtitleCuesJob?.cancel()
        subtitleAutoSyncJob?.cancel()
        subtitleSaveJob?.cancel()
        subtitleRestoreJob?.cancel()
        projectorPowerJob?.cancel()
        clearProjectorErrorJob?.cancel()
        postWakeRefreshJob?.cancel()
        projectorRemoteKeyRefreshJob?.cancel()
        clearRemoteErrorJob?.cancel()
        syncPlayPollJob?.cancel()
        super.onCleared()
    }

    companion object {
        private const val LOCAL_TICK_MS = 1_000L
        private const val SEEK_LOCK_MS = 1_500L
        private const val SUBTITLE_OFFSET_DEBOUNCE_MS = 650L
        private const val PINNED_TRACKS_TTL_MS = 15_000L
        internal const val VOLUME_RESYNC_DELAY_MS = 250L
    }
}
