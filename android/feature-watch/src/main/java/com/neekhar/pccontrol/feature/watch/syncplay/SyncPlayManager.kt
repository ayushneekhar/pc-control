package com.neekhar.pccontrol.feature.watch.syncplay

import com.neekhar.pccontrol.core.network.ApiResult
import com.neekhar.pccontrol.feature.watch.player.WatchPlayerHelpers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Coordinates Jellyfin SyncPlay protocol state, NTP time sync, WebSocket event handling,
 * playback buffering/ready reporting, drift correction, and reconnect recovery for one player session.
 */
class SyncPlayManager(
    private val scope: CoroutineScope,
    private val client: SyncPlayTransport,
    private val bootstrapSession: suspend (forceRefresh: Boolean) -> ApiResult<SyncPlaySessionBootstrapResponse>,
    private val fetchEnrichedGroups: suspend () -> ApiResult<SyncPlayGroupsResponse>,
    private val onToast: (String) -> Unit = {},
    private val monoClockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val timeSync: SyncPlayTimeSyncEstimator = SyncPlayTimeSyncEstimator(monoClockMs = monoClockMs),
    private val driftController: SyncPlayDriftController = SyncPlayDriftController(),
    private val rejoinInitialBackoffMs: Long = REJOIN_INITIAL_BACKOFF_MS,
    private val rejoinMaxBackoffMs: Long = REJOIN_MAX_BACKOFF_MS,
) {
    private val _state = MutableStateFlow(SyncPlayUiState())
    val state: StateFlow<SyncPlayUiState> = _state.asStateFlow()

    private val _commands = MutableSharedFlow<SyncPlayPlayerCommand>(extraBufferCapacity = 32)
    val commands: SharedFlow<SyncPlayPlayerCommand> = _commands.asSharedFlow()

    private var wsCollectJob: Job? = null
    private var periodicSyncJob: Job? = null
    private var bufferingDebounceJob: Job? = null
    private var readySettleJob: Job? = null
    private var rejoinJob: Job? = null

    @Volatile
    private var activeAnchor: SyncPlayAnchor? = null
    @Volatile
    private var lastKnownPlayingAnchor: SyncPlayAnchor? = null
    @Volatile
    private var lastKnownQueueItemId: String? = null
    @Volatile
    private var currentLoadedItemId: String = ""
    @Volatile
    private var currentMediaSourceId: String = ""
    @Volatile
    private var lastExoPositionMs: Long = 0L
    @Volatile
    private var lastExoReady: Boolean = false
    @Volatile
    private var lastExoPlaying: Boolean = false

    @Volatile
    private var intentionalLeave: Boolean = false
    @Volatile
    private var stickyGroupId: String? = null
    @Volatile
    private var stickyGroupName: String? = null
    @Volatile
    private var isSilentRejoinInProgress: Boolean = false
    @Volatile
    private var pendingSilentRejoinReady: Boolean = false

    private var awaitingReadyAfterQueue: Boolean = false
    private var awaitingReadyAfterSeek: Boolean = false
    private var reportedBuffering: Boolean = false
    private var readySentForEpoch: Int = -1
    private var syncEpoch: Int = 0
    private var sessionPlayingReportedItemId: String? = null

    init {
        wsCollectJob = scope.launch {
            client.wsEvents.collect { ev ->
                handleWsEvent(ev)
            }
        }
    }

    fun updateLoadedItem(jellyfinItemId: String, mediaSourceId: String) {
        currentLoadedItemId = jellyfinItemId.trim()
        currentMediaSourceId = mediaSourceId.trim().ifBlank { currentLoadedItemId }
    }

    /**
     * Ensures we have a valid Jellyfin user session token for SyncPlay and refreshes open groups.
     */
    fun refreshOpenGroups() {
        scope.launch {
            _state.update { it.copy(loadingGroups = true, error = null) }
            val sessOk = ensureSessionReady(forceRefresh = false)
            val enriched = runCatching { fetchEnrichedGroups() }.getOrNull()
            val enrichedById = (enriched as? ApiResult.Success)?.data?.groups
                ?.associateBy { it.groupId }
                .orEmpty()

            if (!sessOk) {
                // Still display enriched groups from pc-api if available (e.g. off-Tailscale preview)
                if (enrichedById.isNotEmpty()) {
                    _state.update {
                        it.copy(
                            openGroups = enrichedById.values.toList(),
                            loadingGroups = false,
                        )
                    }
                } else {
                    _state.update {
                        it.copy(
                            loadingGroups = false,
                            error = it.error ?: "Connect to Tailscale to use Watch together.",
                        )
                    }
                }
                return@launch
            }

            when (val direct = executeWithAuthRetry { client.listGroups() }) {
                is SyncPlayHttpResult.Ok -> {
                    val merged = direct.data.map { dto ->
                        val base = dto.toOpenGroup()
                        val extra = enrichedById[base.groupId]
                        if (extra != null) {
                            base.copy(
                                includesCurrentUser = extra.includesCurrentUser,
                                participantDevices = extra.participantDevices,
                                voicePeers = extra.voicePeers,
                                nowPlayingItemId = extra.nowPlayingItemId,
                                nowPlayingSeriesId = extra.nowPlayingSeriesId,
                                nowPlayingTitle = extra.nowPlayingTitle,
                                nowPlayingEpisodeLabel = extra.nowPlayingEpisodeLabel,
                                nowPlayingMediaType = extra.nowPlayingMediaType,
                                nowPlayingPositionTicks = extra.nowPlayingPositionTicks,
                            )
                        } else {
                            base
                        }
                    }
                    _state.update {
                        it.copy(
                            openGroups = merged,
                            loadingGroups = false,
                            error = null,
                        )
                    }
                }
                is SyncPlayHttpResult.Err -> {
                    _state.update {
                        it.copy(
                            openGroups = enrichedById.values.toList(),
                            loadingGroups = false,
                            error = direct.message,
                        )
                    }
                }
            }
        }
    }

    /**
     * Creates a new Jellyfin SyncPlay group and queues the currently loaded item at [positionMs].
     */
    fun createGroupForCurrentItem(
        itemId: String,
        positionMs: Long,
        mediaSourceId: String = "",
        customGroupName: String? = null,
    ) {
        val cleanItemId = itemId.trim()
        if (cleanItemId.isEmpty()) {
            _state.update { it.copy(error = "No Jellyfin item loaded.") }
            return
        }
        updateLoadedItem(cleanItemId, mediaSourceId)
        intentionalLeave = false
        isSilentRejoinInProgress = false
        pendingSilentRejoinReady = false
        rejoinJob?.cancel()
        rejoinJob = null
        scope.launch {
            _state.update {
                it.copy(
                    busy = true,
                    error = null,
                    connectionStatus = SyncPlayConnectionStatus.CONNECTING,
                )
            }
            if (!ensureSessionReady(forceRefresh = false)) {
                _state.update { it.copy(busy = false, connectionStatus = SyncPlayConnectionStatus.DISCONNECTED) }
                return@launch
            }
            if (!client.ensureWebSocketConnected()) {
                _state.update {
                    it.copy(
                        busy = false,
                        connectionStatus = SyncPlayConnectionStatus.DISCONNECTED,
                        error = "Could not connect to Jellyfin WebSocket (check Tailscale).",
                    )
                }
                return@launch
            }
            runInitialTimeSyncBurst()
            val selfName = client.session?.userName?.ifBlank { "ayush" } ?: "ayush"
            val groupName = customGroupName?.trim()?.takeIf { it.isNotEmpty() }
                ?: "${SyncPlayHelpers.formatDisplayName(selfName)}'s group"

            when (val created = executeWithAuthRetry { client.newGroup(groupName) }) {
                is SyncPlayHttpResult.Err -> {
                    _state.update {
                        it.copy(
                            busy = false,
                            error = created.message,
                        )
                    }
                }
                is SyncPlayHttpResult.Ok -> {
                    val info = created.data
                    val resolvedName = info.groupName.ifBlank { groupName }
                    stickyGroupId = info.groupId
                    stickyGroupName = resolvedName
                    beginSyncEpoch(afterQueue = true)
                    _state.update {
                        it.copy(
                            joined = true,
                            busy = false,
                            connectionStatus = SyncPlayConnectionStatus.CONNECTED,
                            groupId = info.groupId,
                            groupName = resolvedName,
                            groupState = SyncPlayGroupState.fromWire(info.state),
                            participants = info.cleanParticipants().ifEmpty { listOf(selfName) },
                            selfUserName = selfName,
                            error = null,
                        )
                    }
                    startPeriodicTimeSync()
                    val startTicks = WatchPlayerHelpers.msToTicks(positionMs.coerceAtLeast(0L))
                    executeWithAuthRetry {
                        client.setNewQueue(
                            itemIds = listOf(cleanItemId),
                            playingItemPosition = 0,
                            startPositionTicks = startTicks,
                        )
                    }
                    reportSessionPlayingBestEffort(cleanItemId, startTicks, isPaused = true)
                    onToast("Watch together started")
                }
            }
        }
    }

    /**
     * Joins an existing Jellyfin SyncPlay group by [groupId].
     * Once initiated, the room stays sticky across flaky-network drops until [leaveGroup] is called.
     */
    fun joinGroup(groupId: String) {
        val cleanGroupId = groupId.trim()
        if (cleanGroupId.isEmpty()) return
        intentionalLeave = false
        stickyGroupId = cleanGroupId
        isSilentRejoinInProgress = false
        pendingSilentRejoinReady = false
        rejoinJob?.cancel()
        rejoinJob = null
        scope.launch {
            _state.update {
                it.copy(
                    busy = true,
                    error = null,
                    groupId = cleanGroupId,
                    connectionStatus = SyncPlayConnectionStatus.CONNECTING,
                )
            }
            if (!ensureSessionReady(forceRefresh = false)) {
                if (!intentionalLeave && stickyGroupId == cleanGroupId) {
                    _state.update {
                        it.copy(
                            joined = true,
                            busy = false,
                            groupId = cleanGroupId,
                            connectionStatus = SyncPlayConnectionStatus.RECONNECTING,
                            error = null,
                        )
                    }
                    scheduleAutoRejoin(immediate = false)
                }
                return@launch
            }
            if (!client.ensureWebSocketConnected()) {
                if (!intentionalLeave && stickyGroupId == cleanGroupId) {
                    _state.update {
                        it.copy(
                            joined = true,
                            busy = false,
                            groupId = cleanGroupId,
                            connectionStatus = SyncPlayConnectionStatus.RECONNECTING,
                            error = null,
                        )
                    }
                    scheduleAutoRejoin(immediate = false)
                }
                return@launch
            }
            runInitialTimeSyncBurst()
            beginSyncEpoch(afterQueue = true)
            when (val joined = executeWithAuthRetry { client.joinGroup(cleanGroupId) }) {
                is SyncPlayHttpResult.Err -> {
                    val definitiveFailure = joined.statusCode == 404 || joined.statusCode == 403
                    if (definitiveFailure) {
                        stickyGroupId = null
                        stickyGroupName = null
                        _state.update {
                            it.copy(
                                joined = false,
                                busy = false,
                                groupId = null,
                                connectionStatus = SyncPlayConnectionStatus.DISCONNECTED,
                                error = joined.message,
                            )
                        }
                    } else if (!intentionalLeave && stickyGroupId == cleanGroupId) {
                        _state.update {
                            it.copy(
                                joined = true,
                                busy = false,
                                groupId = cleanGroupId,
                                connectionStatus = SyncPlayConnectionStatus.RECONNECTING,
                                error = null,
                            )
                        }
                        scheduleAutoRejoin(immediate = false)
                    }
                }
                is SyncPlayHttpResult.Ok -> {
                    val selfName = client.session?.userName?.ifBlank { "ayush" } ?: "ayush"
                    _state.update { cur ->
                        cur.copy(
                            joined = true,
                            busy = false,
                            connectionStatus = SyncPlayConnectionStatus.CONNECTED,
                            groupId = cleanGroupId,
                            selfUserName = selfName,
                            error = null,
                        )
                    }
                    startPeriodicTimeSync()
                    onToast("Joined Watch together")
                }
            }
        }
    }

    /**
     * Called when device connectivity / Tailscale returns or the player resumes so any
     * pending WebSocket or SyncPlay auto-rejoin wakes up immediately instead of waiting out backoff.
     */
    fun onNetworkAvailable() {
        if (intentionalLeave || stickyGroupId.isNullOrBlank()) return
        val st = _state.value
        if (st.connectionStatus == SyncPlayConnectionStatus.CONNECTED &&
            client.isWebSocketConnected &&
            !isSilentRejoinInProgress
        ) {
            return
        }
        client.triggerImmediateReconnect()
        scheduleAutoRejoin(immediate = true)
    }

    /**
     * Loads the current item into an already-joined (e.g. Idle) group or switches to next episode.
     */
    fun queueItemInGroup(itemId: String, positionMs: Long = 0L) {
        val cleanId = itemId.trim()
        if (!_state.value.joined || cleanId.isEmpty()) return
        scope.launch {
            beginSyncEpoch(afterQueue = true)
            val startTicks = WatchPlayerHelpers.msToTicks(positionMs.coerceAtLeast(0L))
            executeWithAuthRetry {
                client.setNewQueue(
                    itemIds = listOf(cleanId),
                    playingItemPosition = 0,
                    startPositionTicks = startTicks,
                )
            }
            reportSessionPlayingBestEffort(cleanId, startTicks, isPaused = true)
        }
    }

    // ------------------------------------------------------------------ Local user actions routed through SyncPlay

    fun requestTogglePlayPause() {
        val st = _state.value
        if (!st.joined) return
        scope.launch {
            when {
                st.groupState == SyncPlayGroupState.IDLE && currentLoadedItemId.isNotBlank() -> {
                    queueItemInGroup(currentLoadedItemId, lastExoPositionMs)
                }
                st.groupState == SyncPlayGroupState.PLAYING || lastExoPlaying -> {
                    executeWithAuthRetry { client.pause() }
                }
                else -> {
                    executeWithAuthRetry { client.unpause() }
                }
            }
        }
    }

    fun requestPause() {
        if (!_state.value.joined) return
        scope.launch {
            executeWithAuthRetry { client.pause() }
        }
    }

    fun requestUnpause() {
        if (!_state.value.joined) return
        scope.launch {
            executeWithAuthRetry { client.unpause() }
        }
    }

    fun requestSeek(positionMs: Long) {
        if (!_state.value.joined) return
        val ticks = WatchPlayerHelpers.msToTicks(positionMs.coerceAtLeast(0L))
        scope.launch {
            beginSyncEpoch(afterSeek = true)
            executeWithAuthRetry { client.seek(ticks) }
        }
    }

    // ------------------------------------------------------------------ ExoPlayer feedback callbacks

    /**
     * Called whenever ExoPlayer's playback state or playing state changes.
     */
    fun onExoStateChanged(
        isReady: Boolean,
        isBuffering: Boolean,
        isPlaying: Boolean,
        positionMs: Long,
    ) {
        lastExoReady = isReady
        lastExoPlaying = isPlaying
        lastExoPositionMs = positionMs.coerceAtLeast(0L)

        val st = _state.value
        if (!st.joined) return

        val plId = st.currentPlaylistItemId
        val suppressBuffering = isSilentRejoinInProgress ||
            pendingSilentRejoinReady ||
            st.connectionStatus == SyncPlayConnectionStatus.RECONNECTING ||
            st.connectionStatus == SyncPlayConnectionStatus.CONNECTING
        if (isBuffering) {
            readySettleJob?.cancel()
            // Never emit Buffering during silent rejoin/reconnect or while already waiting on Ready handshake
            val expectedToPlay = st.groupState == SyncPlayGroupState.PLAYING
            if (expectedToPlay && !suppressBuffering && !awaitingReadyAfterQueue && !awaitingReadyAfterSeek && !reportedBuffering && !plId.isNullOrBlank()) {
                _state.update { it.copy(isLocalBuffering = true) }
                bufferingDebounceJob?.cancel()
                bufferingDebounceJob = scope.launch {
                    delay(BUFFERING_REPORT_DEBOUNCE_MS)
                    val cur = _state.value
                    val curPl = cur.currentPlaylistItemId
                    val curSuppressed = isSilentRejoinInProgress ||
                        pendingSilentRejoinReady ||
                        cur.connectionStatus == SyncPlayConnectionStatus.RECONNECTING ||
                        cur.connectionStatus == SyncPlayConnectionStatus.CONNECTING
                    if (cur.joined && !lastExoReady && !reportedBuffering && !curSuppressed && !curPl.isNullOrBlank() &&
                        !awaitingReadyAfterQueue && !awaitingReadyAfterSeek
                    ) {
                        reportedBuffering = true
                        activeAnchor = null
                        driftController.reset()
                        beginSyncEpoch(keepReportedBuffering = true)
                        executeWithAuthRetry {
                            client.reportBuffering(
                                whenUtc = timeSync.nowServerIso(),
                                positionTicks = WatchPlayerHelpers.msToTicks(lastExoPositionMs),
                                isPlaying = true,
                                playlistItemId = curPl,
                            )
                        }
                    }
                }
            }
        } else if (isReady) {
            bufferingDebounceJob?.cancel()
            if (st.isLocalBuffering) {
                _state.update { it.copy(isLocalBuffering = false) }
            }
            maybeSendReady(positionMs = lastExoPositionMs, isPlaying = isPlaying)
        }
    }

    /**
     * Called by the player right after applying a programmatic SyncPlay seek/pause so offline
     * files (which may remain `STATE_READY` without ever entering `STATE_BUFFERING`) still
     * immediately complete the Jellyfin `Ready` handshake.
     */
    fun onProgrammaticSeekApplied(isReady: Boolean, positionMs: Long) {
        lastExoReady = isReady
        lastExoPositionMs = positionMs.coerceAtLeast(0L)
        if (!_state.value.joined) return
        if (isReady) {
            scheduleReadyIfSettled(positionMs, isPlaying = pendingSilentRejoinReady)
        }
    }

    /**
     * Called every ~500ms while the player is active to run smooth drift correction.
     */
    fun onPositionTick(
        positionMs: Long,
        durationMs: Long,
        isPlaying: Boolean,
        isBuffering: Boolean,
        isScrubbing: Boolean,
    ) {
        lastExoPositionMs = positionMs.coerceAtLeast(0L)
        lastExoPlaying = isPlaying
        val st = _state.value
        if (!st.joined) return
        if (st.groupState != SyncPlayGroupState.PLAYING || !isPlaying || isBuffering || isScrubbing) {
            if (st.driftSpeed != 1.0f) {
                _state.update { it.copy(driftSpeed = 1.0f) }
                _commands.tryEmit(SyncPlayPlayerCommand.SetDriftSpeed(1.0f))
            }
            return
        }

        val action = driftController.evaluate(
            anchor = activeAnchor,
            nowServerEpochMs = timeSync.nowServerEpochMs(),
            actualPositionMs = positionMs,
            nowMonoMs = monoClockMs(),
            durationMs = durationMs,
        )
        when (action) {
            is SyncPlayDriftAction.InSync -> {
                if (st.driftSpeed != 1.0f) {
                    _commands.tryEmit(SyncPlayPlayerCommand.SetDriftSpeed(1.0f))
                }
                _state.update { it.copy(driftMs = action.driftMs, driftSpeed = 1.0f) }
            }
            is SyncPlayDriftAction.AdjustSpeed -> {
                if (kotlin.math.abs(st.driftSpeed - action.speed) >= 0.005f) {
                    _commands.tryEmit(SyncPlayPlayerCommand.SetDriftSpeed(action.speed))
                }
                _state.update { it.copy(driftMs = action.driftMs, driftSpeed = action.speed) }
            }
            is SyncPlayDriftAction.HardSeek -> {
                if (st.driftSpeed != 1.0f) {
                    _commands.tryEmit(SyncPlayPlayerCommand.SetDriftSpeed(1.0f))
                }
                _state.update { it.copy(driftMs = action.driftMs, driftSpeed = 1.0f) }
                _commands.tryEmit(SyncPlayPlayerCommand.LocalCatchUpSeek(action.targetPositionMs))
            }
        }
    }

    // ------------------------------------------------------------------ Leave & cleanup

    /**
     * Leaves the current SyncPlay group using a NonCancellable application-lifetime scope
     * so exiting the player (`onCleared` / Back) never drops the `/SyncPlay/Leave` POST.
     */
    fun leaveGroup(disconnectSocket: Boolean = true, showLeaveToast: Boolean = false) {
        intentionalLeave = true
        val wasJoined = _state.value.joined || !stickyGroupId.isNullOrBlank()
        val prevPlayingItem = sessionPlayingReportedItemId
        val prevPosMs = lastExoPositionMs
        rejoinJob?.cancel()
        rejoinJob = null
        resetLocalGroupState(clearSticky = true)
        if (showLeaveToast && wasJoined) {
            onToast("Left Watch together")
        }
        cleanupScope.launch {
            withContext(NonCancellable) {
                if (wasJoined) {
                    runCatching { client.leaveGroup() }
                }
                if (!prevPlayingItem.isNullOrBlank()) {
                    runCatching {
                        client.reportSessionStopped(
                            JfSessionPlayingRequest(
                                itemId = prevPlayingItem,
                                mediaSourceId = currentMediaSourceId.ifBlank { prevPlayingItem },
                                positionTicks = WatchPlayerHelpers.msToTicks(prevPosMs),
                                isPaused = true,
                            ),
                        )
                    }
                }
                if (disconnectSocket) {
                    client.disconnectWebSocket()
                }
            }
        }
    }

    fun release() {
        leaveGroup(disconnectSocket = true, showLeaveToast = false)
        wsCollectJob?.cancel()
        periodicSyncJob?.cancel()
        bufferingDebounceJob?.cancel()
        readySettleJob?.cancel()
        rejoinJob?.cancel()
    }

    // ------------------------------------------------------------------ WebSocket message handling

    private suspend fun handleWsEvent(event: SyncPlayWsEvent) {
        when (event) {
            is SyncPlayWsEvent.Connected -> {
                if (intentionalLeave) return
                val sticky = stickyGroupId
                val needsSilentRejoin = !sticky.isNullOrBlank() && (
                    event.isReconnect ||
                        isSilentRejoinInProgress ||
                        _state.value.connectionStatus == SyncPlayConnectionStatus.RECONNECTING
                    )
                if (needsSilentRejoin) {
                    scheduleAutoRejoin(immediate = true)
                } else {
                    _state.update { it.copy(connectionStatus = SyncPlayConnectionStatus.CONNECTED, error = null) }
                }
            }
            is SyncPlayWsEvent.Reconnecting -> {
                if (!intentionalLeave && (!stickyGroupId.isNullOrBlank() || _state.value.joined)) {
                    bufferingDebounceJob?.cancel()
                    _state.update { cur ->
                        cur.copy(
                            joined = true,
                            groupId = cur.groupId ?: stickyGroupId,
                            groupName = cur.groupName ?: stickyGroupName,
                            connectionStatus = SyncPlayConnectionStatus.RECONNECTING,
                            isLocalBuffering = false,
                            error = null,
                        )
                    }
                }
            }
            is SyncPlayWsEvent.Disconnected -> {
                if (!intentionalLeave && !stickyGroupId.isNullOrBlank()) {
                    bufferingDebounceJob?.cancel()
                    _state.update { cur ->
                        cur.copy(
                            joined = true,
                            groupId = cur.groupId ?: stickyGroupId,
                            groupName = cur.groupName ?: stickyGroupName,
                            connectionStatus = SyncPlayConnectionStatus.RECONNECTING,
                            isLocalBuffering = false,
                            error = null,
                        )
                    }
                    scheduleAutoRejoin(immediate = false)
                } else {
                    _state.update { it.copy(connectionStatus = SyncPlayConnectionStatus.DISCONNECTED) }
                }
            }
            is SyncPlayWsEvent.Message -> handleWsMessage(event.message)
        }
    }

    private fun scheduleAutoRejoin(immediate: Boolean) {
        if (intentionalLeave || stickyGroupId.isNullOrBlank()) return
        if (!immediate && rejoinJob?.isActive == true) return
        if (immediate) {
            rejoinJob?.cancel()
        }
        rejoinJob = scope.launch {
            runAutoRejoinLoop(startImmediately = immediate)
        }
    }

    private suspend fun runAutoRejoinLoop(startImmediately: Boolean) {
        var backoffMs = rejoinInitialBackoffMs.coerceAtLeast(1L)
        var attempt = 0
        var consecutiveMissingChecks = 0

        while (scope.isActive && !intentionalLeave) {
            val gid = stickyGroupId?.takeIf { it.isNotBlank() } ?: return
            if (attempt > 0 || !startImmediately) {
                delay(backoffMs)
                backoffMs = (backoffMs * 2L).coerceAtMost(rejoinMaxBackoffMs.coerceAtLeast(backoffMs))
            }
            if (!scope.isActive || intentionalLeave || stickyGroupId != gid) return
            attempt += 1

            isSilentRejoinInProgress = true
            bufferingDebounceJob?.cancel()
            _state.update { cur ->
                cur.copy(
                    joined = true,
                    busy = false,
                    groupId = gid,
                    groupName = cur.groupName ?: stickyGroupName,
                    connectionStatus = SyncPlayConnectionStatus.RECONNECTING,
                    isLocalBuffering = false,
                    error = null,
                )
            }

            if (!ensureSessionReady(forceRefresh = attempt > 1)) {
                _state.update { it.copy(error = null, connectionStatus = SyncPlayConnectionStatus.RECONNECTING) }
                continue
            }
            if (!client.ensureWebSocketConnected()) {
                continue
            }
            runInitialTimeSyncBurst()

            val listRes = executeWithAuthRetry { client.listGroups() }
            if (listRes is SyncPlayHttpResult.Err) {
                continue
            }
            val match = (listRes as SyncPlayHttpResult.Ok).data.firstOrNull { it.groupId == gid }
            if (match != null) {
                consecutiveMissingChecks = 0
                val participants = match.cleanParticipants()
                stickyGroupName = match.groupName.ifBlank { stickyGroupName }
                _state.update { cur ->
                    cur.copy(
                        groupName = match.groupName.ifBlank { cur.groupName },
                        groupState = SyncPlayGroupState.fromWire(match.state),
                        participants = participants.ifEmpty { cur.participants },
                    )
                }
            }

            beginSyncEpoch(afterQueue = true)
            when (val joinRes = executeWithAuthRetry { client.joinGroup(gid) }) {
                is SyncPlayHttpResult.Ok -> {
                    val selfName = client.session?.userName?.ifBlank { _state.value.selfUserName }
                        ?: _state.value.selfUserName
                    _state.update { cur ->
                        cur.copy(
                            joined = true,
                            busy = false,
                            connectionStatus = SyncPlayConnectionStatus.CONNECTED,
                            groupId = gid,
                            selfUserName = selfName,
                            error = null,
                        )
                    }
                    startPeriodicTimeSync()
                    return
                }
                is SyncPlayHttpResult.Err -> {
                    if (joinRes.statusCode == 404 || (match == null && ++consecutiveMissingChecks >= 2)) {
                        intentionalLeave = true
                        resetLocalGroupState(clearSticky = true)
                        onToast("Watch together group ended")
                        return
                    }
                    // Transient network/server failure: keep room sticky and retry with backoff
                }
            }
        }
    }

    private fun handleWsMessage(msg: SyncPlayWsMessage) {
        when (msg) {
            is SyncPlayWsMessage.GroupJoined -> {
                if (intentionalLeave) return
                val info = msg.group
                val resolvedGroupId = msg.groupId.ifBlank { info.groupId }
                val resolvedGroupName = info.groupName.ifBlank { _state.value.groupName ?: stickyGroupName ?: "SyncPlay group" }
                if (resolvedGroupId.isNotBlank()) {
                    stickyGroupId = resolvedGroupId
                    stickyGroupName = resolvedGroupName
                }
                _state.update { cur ->
                    cur.copy(
                        joined = true,
                        busy = false,
                        connectionStatus = SyncPlayConnectionStatus.CONNECTED,
                        groupId = resolvedGroupId,
                        groupName = resolvedGroupName,
                        groupState = SyncPlayGroupState.fromWire(info.state),
                        participants = info.cleanParticipants().ifEmpty { cur.participants },
                        error = null,
                    )
                }
            }
            is SyncPlayWsMessage.GroupLeft,
            is SyncPlayWsMessage.NotInGroup,
            -> {
                if (intentionalLeave || stickyGroupId.isNullOrBlank()) {
                    if (_state.value.joined) {
                        resetLocalGroupState(clearSticky = true)
                    }
                } else {
                    // Server evicted our dropped session during a network blip: keep room sticky and silently rejoin!
                    bufferingDebounceJob?.cancel()
                    _state.update { cur ->
                        cur.copy(
                            joined = true,
                            groupId = cur.groupId ?: stickyGroupId,
                            groupName = cur.groupName ?: stickyGroupName,
                            connectionStatus = SyncPlayConnectionStatus.RECONNECTING,
                            isLocalBuffering = false,
                            error = null,
                        )
                    }
                    scheduleAutoRejoin(immediate = true)
                }
            }
            is SyncPlayWsMessage.GroupDoesNotExist -> {
                if (intentionalLeave) return
                intentionalLeave = true
                rejoinJob?.cancel()
                rejoinJob = null
                resetLocalGroupState(clearSticky = true)
                _state.update { it.copy(error = "That Watch together group no longer exists.") }
                onToast("Watch together group ended")
            }
            is SyncPlayWsMessage.LibraryAccessDenied -> {
                _state.update { it.copy(error = "Library access denied for this group.") }
            }
            is SyncPlayWsMessage.UserJoined -> {
                val alreadyPresent = _state.value.participants.any { it.equals(msg.username, ignoreCase = true) }
                _state.update { cur ->
                    val next = if (cur.participants.any { it.equals(msg.username, ignoreCase = true) }) {
                        cur.participants
                    } else {
                        cur.participants + msg.username
                    }
                    cur.copy(participants = next)
                }
                if (!alreadyPresent && !msg.username.equals(_state.value.selfUserName, ignoreCase = true)) {
                    onToast("${SyncPlayHelpers.formatDisplayName(msg.username)} joined")
                }
            }
            is SyncPlayWsMessage.UserLeft -> {
                _state.update { cur ->
                    cur.copy(
                        participants = cur.participants.filterNot {
                            it.equals(msg.username, ignoreCase = true)
                        },
                    )
                }
                if (!msg.username.equals(_state.value.selfUserName, ignoreCase = true)) {
                    onToast("${SyncPlayHelpers.formatDisplayName(msg.username)} left")
                }
            }
            is SyncPlayWsMessage.StateUpdate -> {
                _state.update { cur ->
                    cur.copy(
                        groupState = msg.state,
                        stateReason = msg.reason,
                    )
                }
                if (msg.state != SyncPlayGroupState.PLAYING) {
                    driftController.reset()
                    if (_state.value.driftSpeed != 1.0f) {
                        _state.update { it.copy(driftSpeed = 1.0f) }
                        _commands.tryEmit(SyncPlayPlayerCommand.SetDriftSpeed(1.0f))
                    }
                }
            }
            is SyncPlayWsMessage.PlayQueue -> {
                handlePlayQueue(msg.queue)
            }
            is SyncPlayWsMessage.Command -> {
                handleSyncPlayCommand(msg.command)
            }
            is SyncPlayWsMessage.KeepAlive,
            is SyncPlayWsMessage.ForceKeepAlive,
            -> {}
        }
    }

    private fun estimateLiveQueuePositionMs(
        queue: JfPlayQueueUpdate,
        basePosMs: Long,
        normQueueItem: String,
    ): Long {
        if (!queue.isPlaying) return basePosMs
        val nowServerMs = timeSync.nowServerEpochMs()
        val lastUpdateMs = SyncPlayTimeSyncEstimator.parseServerIsoToEpochMs(queue.lastUpdate)
        if (lastUpdateMs != null && nowServerMs >= lastUpdateMs) {
            val elapsedMs = (nowServerMs - lastUpdateMs).coerceAtLeast(0L)
            return (basePosMs + elapsedMs).coerceAtLeast(0L)
        }
        val prevAnchor = lastKnownPlayingAnchor
        if (prevAnchor != null && prevAnchor.isPlaying && SyncPlayHelpers.normalizeItemId(lastKnownQueueItemId) == normQueueItem) {
            return driftController.expectedPositionMs(prevAnchor, nowServerMs)
        }
        return basePosMs
    }

    private fun handlePlayQueue(queue: JfPlayQueueUpdate) {
        val item = queue.currentItem
        if (item == null || item.itemId.isBlank()) {
            isSilentRejoinInProgress = false
            pendingSilentRejoinReady = false
            _state.update {
                it.copy(
                    currentPlaylistItemId = null,
                    currentQueueItemId = null,
                )
            }
            return
        }

        val basePosMs = WatchPlayerHelpers.ticksToMs(queue.startPositionTicks)
        val normQueueItem = SyncPlayHelpers.normalizeItemId(item.itemId)
        val normCurrentItem = SyncPlayHelpers.normalizeItemId(currentLoadedItemId)
        val livePosMs = estimateLiveQueuePositionMs(queue, basePosMs, normQueueItem)
        val silentPlayingRejoin = isSilentRejoinInProgress && queue.isPlaying
        val smoothPlayingJoin = queue.isPlaying && (silentPlayingRejoin || normQueueItem == normCurrentItem)

        beginSyncEpoch(afterQueue = true)
        driftController.reset()
        lastKnownQueueItemId = item.itemId
        if (queue.isPlaying) {
            val playingAnchor = SyncPlayAnchor(
                serverEpochMs = timeSync.nowServerEpochMs(),
                positionMs = livePosMs,
                isPlaying = true,
            )
            activeAnchor = playingAnchor
            lastKnownPlayingAnchor = playingAnchor
        } else {
            activeAnchor = null
        }
        _state.update { cur ->
            cur.copy(
                currentPlaylistItemId = item.playlistItemId.takeIf { id -> id.isNotBlank() },
                currentQueueItemId = item.itemId,
                groupState = if (queue.isPlaying) SyncPlayGroupState.PLAYING else cur.groupState,
                driftSpeed = 1.0f,
                isLocalBuffering = false,
            )
        }
        _commands.tryEmit(SyncPlayPlayerCommand.SetDriftSpeed(1.0f))

        reportSessionPlayingBestEffort(
            itemId = item.itemId,
            posTicks = WatchPlayerHelpers.msToTicks(livePosMs),
            isPaused = !queue.isPlaying,
        )

        if (normQueueItem != normCurrentItem) {
            // Group is watching a different item/episode: switch player (offline if available, else stream)
            pendingSilentRejoinReady = silentPlayingRejoin
            lastExoReady = false
            _commands.tryEmit(
                SyncPlayPlayerCommand.SwitchItem(
                    jellyfinItemId = item.itemId,
                    startPositionMs = livePosMs,
                    autoPlay = silentPlayingRejoin,
                ),
            )
        } else if (smoothPlayingJoin) {
            // Room is already playing the same item (e.g. local downloaded file on silent rejoin):
            // seek smoothly locally BEFORE reporting Ready(isPlaying = true), avoiding room-wide Pause/Buffering!
            pendingSilentRejoinReady = true
            val driftFromLive = kotlin.math.abs(lastExoPositionMs - livePosMs)
            if (driftFromLive > SILENT_REJOIN_SEEK_THRESHOLD_MS) {
                _commands.tryEmit(
                    SyncPlayPlayerCommand.LocalCatchUpSeek(
                        positionMs = livePosMs,
                        ensurePlaying = true,
                    ),
                )
                if (lastExoReady) {
                    scheduleReadyIfSettled(livePosMs, isPlaying = true)
                }
            } else {
                if (!lastExoPlaying) {
                    _commands.tryEmit(
                        SyncPlayPlayerCommand.ScheduleUnpause(
                            positionMs = lastExoPositionMs,
                            delayMs = 0L,
                        ),
                    )
                }
                if (lastExoReady) {
                    maybeSendReady(positionMs = lastExoPositionMs, isPlaying = true)
                }
            }
        } else {
            // Room is paused/waiting on same item: seek & pause so we complete the Ready handshake cleanly
            pendingSilentRejoinReady = false
            isSilentRejoinInProgress = false
            _commands.tryEmit(SyncPlayPlayerCommand.SeekAndPause(basePosMs))
            if (lastExoReady) {
                scheduleReadyIfSettled(basePosMs, isPlaying = false)
            }
        }
    }

    private fun handleSyncPlayCommand(cmd: JfSendCommand) {
        val posMs = cmd.positionTicks?.let { WatchPlayerHelpers.ticksToMs(it) }
        if (cmd.playlistItemId.isNotBlank() && !cmd.playlistItemId.all { it == '0' || it == '-' }) {
            _state.update { it.copy(currentPlaylistItemId = cmd.playlistItemId) }
        }

        when (cmd.command.trim()) {
            "Unpause" -> {
                val basePosMs = posMs ?: lastExoPositionMs
                val whenServerMs = SyncPlayTimeSyncEstimator.parseServerIsoToEpochMs(cmd.whenUtc)
                    ?: timeSync.nowServerEpochMs()
                val delayMs = timeSync.delayUntilServerMs(whenServerMs)

                awaitingReadyAfterQueue = false
                awaitingReadyAfterSeek = false
                reportedBuffering = false
                isSilentRejoinInProgress = false
                pendingSilentRejoinReady = false
                readySettleJob?.cancel()
                bufferingDebounceJob?.cancel()

                val unpauseAnchor = SyncPlayAnchor(
                    serverEpochMs = whenServerMs,
                    positionMs = basePosMs,
                    isPlaying = true,
                )
                activeAnchor = unpauseAnchor
                lastKnownPlayingAnchor = unpauseAnchor
                driftController.reset()
                _state.update {
                    it.copy(
                        groupState = SyncPlayGroupState.PLAYING,
                        isLocalBuffering = false,
                        driftMs = 0L,
                        driftSpeed = 1.0f,
                    )
                }
                _commands.tryEmit(SyncPlayPlayerCommand.SetDriftSpeed(1.0f))

                if (delayMs > SCHEDULE_THRESHOLD_MS) {
                    _commands.tryEmit(
                        SyncPlayPlayerCommand.ScheduleUnpause(
                            positionMs = basePosMs,
                            delayMs = delayMs,
                        ),
                    )
                } else {
                    val elapsedMs = (-delayMs).coerceAtLeast(0L)
                    _commands.tryEmit(
                        SyncPlayPlayerCommand.ScheduleUnpause(
                            positionMs = basePosMs + elapsedMs,
                            delayMs = 0L,
                        ),
                    )
                }
            }

            "Pause" -> {
                activeAnchor = SyncPlayAnchor(
                    serverEpochMs = timeSync.nowServerEpochMs(),
                    positionMs = posMs ?: lastExoPositionMs,
                    isPlaying = false,
                )
                driftController.reset()
                _state.update { it.copy(driftSpeed = 1.0f) }
                _commands.tryEmit(SyncPlayPlayerCommand.SetDriftSpeed(1.0f))
                _commands.tryEmit(SyncPlayPlayerCommand.PauseAt(posMs))
            }

            "Seek" -> {
                val targetMs = posMs ?: 0L
                activeAnchor = null
                driftController.reset()
                beginSyncEpoch(afterSeek = true)
                _state.update {
                    it.copy(
                        groupState = SyncPlayGroupState.WAITING,
                        driftSpeed = 1.0f,
                    )
                }
                _commands.tryEmit(SyncPlayPlayerCommand.SetDriftSpeed(1.0f))
                _commands.tryEmit(SyncPlayPlayerCommand.SeekAndPause(targetMs))
                if (lastExoReady) {
                    scheduleReadyIfSettled(targetMs)
                }
            }

            "Stop" -> {
                activeAnchor = null
                driftController.reset()
                _state.update { it.copy(driftSpeed = 1.0f) }
                _commands.tryEmit(SyncPlayPlayerCommand.SetDriftSpeed(1.0f))
                _commands.tryEmit(SyncPlayPlayerCommand.PauseAt(null))
            }
        }
    }

    // ------------------------------------------------------------------ Ready handshake & time sync

    private fun beginSyncEpoch(
        afterQueue: Boolean = false,
        afterSeek: Boolean = false,
        keepReportedBuffering: Boolean = false,
    ) {
        syncEpoch += 1
        if (afterQueue) awaitingReadyAfterQueue = true
        if (afterSeek) awaitingReadyAfterSeek = true
        if (!keepReportedBuffering) reportedBuffering = false
    }

    private fun scheduleReadyIfSettled(positionMs: Long, isPlaying: Boolean = false) {
        val targetEpoch = syncEpoch
        readySettleJob?.cancel()
        readySettleJob = scope.launch {
            delay(120L)
            if (targetEpoch == syncEpoch && lastExoReady) {
                maybeSendReady(positionMs = positionMs, isPlaying = isPlaying)
            }
        }
    }

    private fun maybeSendReady(positionMs: Long, isPlaying: Boolean) {
        val st = _state.value
        val plId = st.currentPlaylistItemId
        if (!st.joined || plId.isNullOrBlank()) return
        val needsReady = awaitingReadyAfterQueue || awaitingReadyAfterSeek || reportedBuffering || pendingSilentRejoinReady
        if (!needsReady || readySentForEpoch == syncEpoch) return

        readySentForEpoch = syncEpoch
        val silentPlaying = pendingSilentRejoinReady
        val wasWaitingOrPaused = awaitingReadyAfterQueue || awaitingReadyAfterSeek ||
            reportedBuffering || st.groupState == SyncPlayGroupState.WAITING
        awaitingReadyAfterQueue = false
        awaitingReadyAfterSeek = false
        reportedBuffering = false
        pendingSilentRejoinReady = false
        isSilentRejoinInProgress = false

        val reportIsPlaying = if (silentPlaying) {
            true
        } else if (wasWaitingOrPaused) {
            false
        } else {
            isPlaying
        }

        scope.launch {
            executeWithAuthRetry {
                client.reportReady(
                    whenUtc = timeSync.nowServerIso(),
                    positionTicks = WatchPlayerHelpers.msToTicks(positionMs.coerceAtLeast(0L)),
                    isPlaying = reportIsPlaying,
                    playlistItemId = plId,
                )
            }
        }
    }

    private suspend fun runInitialTimeSyncBurst() {
        repeat(INITIAL_TIME_SYNC_SAMPLES) { idx ->
            when (val res = client.measureUtcTime()) {
                is SyncPlayHttpResult.Ok -> {
                    timeSync.recordSample(res.data)
                    _state.update {
                        it.copy(
                            pingMs = timeSync.pingMs,
                            timeOffsetMs = timeSync.offsetMs,
                        )
                    }
                }
                is SyncPlayHttpResult.Err -> {
                    if (idx == 0) return
                }
            }
            if (idx + 1 < INITIAL_TIME_SYNC_SAMPLES) {
                delay(40L)
            }
        }
        if (timeSync.hasSync) {
            runCatching { client.ping(timeSync.pingMs) }
        }
    }

    private fun startPeriodicTimeSync() {
        periodicSyncJob?.cancel()
        periodicSyncJob = scope.launch {
            while (isActive && _state.value.joined) {
                delay(PERIODIC_TIME_SYNC_MS)
                if (!_state.value.joined) break
                val sampleRes = client.measureUtcTime()
                if (sampleRes is SyncPlayHttpResult.Ok) {
                    timeSync.recordSample(sampleRes.data)
                    _state.update {
                        it.copy(
                            pingMs = timeSync.pingMs,
                            timeOffsetMs = timeSync.offsetMs,
                        )
                    }
                    runCatching { client.ping(timeSync.pingMs) }
                }
            }
        }
    }

    private fun reportSessionPlayingBestEffort(itemId: String, posTicks: Long, isPaused: Boolean) {
        val cleanId = itemId.trim()
        if (cleanId.isEmpty()) return
        sessionPlayingReportedItemId = cleanId
        scope.launch {
            runCatching {
                client.reportSessionPlaying(
                    JfSessionPlayingRequest(
                        itemId = cleanId,
                        mediaSourceId = currentMediaSourceId.ifBlank { cleanId },
                        positionTicks = posTicks.coerceAtLeast(0L),
                        isPaused = isPaused,
                        canSeek = true,
                        playMethod = "DirectPlay",
                    ),
                )
            }
        }
    }

    private suspend fun ensureSessionReady(forceRefresh: Boolean): Boolean {
        val existing = client.session
        if (!forceRefresh && existing != null && existing.accessToken.isNotBlank() && existing.jellyfinUrl.isNotBlank()) {
            return true
        }
        return when (val res = bootstrapSession(forceRefresh)) {
            is ApiResult.Success -> {
                val sess = res.data
                if (sess.accessToken.isBlank() || sess.jellyfinUrl.isBlank()) {
                    _state.update { it.copy(error = "Jellyfin SyncPlay session unavailable.") }
                    false
                } else {
                    client.updateSession(sess)
                    _state.update { it.copy(selfUserName = sess.userName.ifBlank { "ayush" }) }
                    true
                }
            }
            is ApiResult.Error -> {
                val msg = if (res.statusCode == 0 ||
                    (res.statusCode == 403 && res.rawBody?.contains("tailscaleRequired") == true)
                ) {
                    "Connect to Tailscale to use Watch together."
                } else {
                    res.message
                }
                _state.update { it.copy(error = msg) }
                false
            }
        }
    }

    private suspend fun <T> executeWithAuthRetry(
        call: suspend () -> SyncPlayHttpResult<T>,
    ): SyncPlayHttpResult<T> {
        val first = call()
        if (first is SyncPlayHttpResult.Err && first.statusCode == 401) {
            if (ensureSessionReady(forceRefresh = true)) {
                return call()
            }
        }
        return first
    }

    private fun resetLocalGroupState(clearSticky: Boolean = false) {
        periodicSyncJob?.cancel()
        bufferingDebounceJob?.cancel()
        readySettleJob?.cancel()
        activeAnchor = null
        awaitingReadyAfterQueue = false
        awaitingReadyAfterSeek = false
        reportedBuffering = false
        pendingSilentRejoinReady = false
        isSilentRejoinInProgress = false
        sessionPlayingReportedItemId = null
        if (clearSticky) {
            stickyGroupId = null
            stickyGroupName = null
            lastKnownPlayingAnchor = null
            lastKnownQueueItemId = null
        }
        driftController.reset()
        _commands.tryEmit(SyncPlayPlayerCommand.SetDriftSpeed(1.0f))
        _state.update { cur ->
            cur.copy(
                joined = false,
                busy = false,
                connectionStatus = if (clearSticky) SyncPlayConnectionStatus.DISCONNECTED else cur.connectionStatus,
                groupId = null,
                groupName = null,
                groupState = SyncPlayGroupState.IDLE,
                stateReason = null,
                participants = emptyList(),
                currentPlaylistItemId = null,
                currentQueueItemId = null,
                driftMs = 0L,
                driftSpeed = 1.0f,
                isLocalBuffering = false,
            )
        }
    }

    companion object {
        private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private const val INITIAL_TIME_SYNC_SAMPLES = 5
        private const val PERIODIC_TIME_SYNC_MS = 30_000L
        private const val SCHEDULE_THRESHOLD_MS = 20L
        private const val BUFFERING_REPORT_DEBOUNCE_MS = 250L
        private const val REJOIN_INITIAL_BACKOFF_MS = 1_000L
        private const val REJOIN_MAX_BACKOFF_MS = 15_000L
        private const val SILENT_REJOIN_SEEK_THRESHOLD_MS = 350L
    }
}
