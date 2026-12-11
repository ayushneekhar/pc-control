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
    private val client: SyncPlayClient,
    private val bootstrapSession: suspend (forceRefresh: Boolean) -> ApiResult<SyncPlaySessionBootstrapResponse>,
    private val fetchEnrichedGroups: suspend () -> ApiResult<SyncPlayGroupsResponse>,
    private val onToast: (String) -> Unit = {},
    private val monoClockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val timeSync: SyncPlayTimeSyncEstimator = SyncPlayTimeSyncEstimator(monoClockMs = monoClockMs),
    private val driftController: SyncPlayDriftController = SyncPlayDriftController(),
) {
    private val _state = MutableStateFlow(SyncPlayUiState())
    val state: StateFlow<SyncPlayUiState> = _state.asStateFlow()

    private val _commands = MutableSharedFlow<SyncPlayPlayerCommand>(extraBufferCapacity = 32)
    val commands: SharedFlow<SyncPlayPlayerCommand> = _commands.asSharedFlow()

    private var wsCollectJob: Job? = null
    private var periodicSyncJob: Job? = null
    private var bufferingDebounceJob: Job? = null
    private var readySettleJob: Job? = null

    @Volatile
    private var activeAnchor: SyncPlayAnchor? = null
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
                    beginSyncEpoch(afterQueue = true)
                    _state.update {
                        it.copy(
                            joined = true,
                            busy = false,
                            connectionStatus = SyncPlayConnectionStatus.CONNECTED,
                            groupId = info.groupId,
                            groupName = info.groupName.ifBlank { groupName },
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
     */
    fun joinGroup(groupId: String) {
        val cleanGroupId = groupId.trim()
        if (cleanGroupId.isEmpty()) return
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
            beginSyncEpoch(afterQueue = true)
            when (val joined = executeWithAuthRetry { client.joinGroup(cleanGroupId) }) {
                is SyncPlayHttpResult.Err -> {
                    _state.update {
                        it.copy(
                            busy = false,
                            error = joined.message,
                        )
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
        if (isBuffering) {
            readySettleJob?.cancel()
            // Never emit Buffering while the group is already waiting for a seek/queue Ready handshake
            val expectedToPlay = st.groupState == SyncPlayGroupState.PLAYING
            if (expectedToPlay && !awaitingReadyAfterQueue && !awaitingReadyAfterSeek && !reportedBuffering && !plId.isNullOrBlank()) {
                _state.update { it.copy(isLocalBuffering = true) }
                bufferingDebounceJob?.cancel()
                bufferingDebounceJob = scope.launch {
                    delay(BUFFERING_REPORT_DEBOUNCE_MS)
                    val cur = _state.value
                    val curPl = cur.currentPlaylistItemId
                    if (cur.joined && !lastExoReady && !reportedBuffering && !curPl.isNullOrBlank() &&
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
            scheduleReadyIfSettled(positionMs)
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
        val wasJoined = _state.value.joined
        val prevPlayingItem = sessionPlayingReportedItemId
        val prevPosMs = lastExoPositionMs
        resetLocalGroupState()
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
    }

    // ------------------------------------------------------------------ WebSocket message handling

    private suspend fun handleWsEvent(event: SyncPlayWsEvent) {
        when (event) {
            is SyncPlayWsEvent.Connected -> {
                _state.update { it.copy(connectionStatus = SyncPlayConnectionStatus.CONNECTED, error = null) }
                if (event.isReconnect && _state.value.joined) {
                    handleReconnectRecovery()
                }
            }
            is SyncPlayWsEvent.Reconnecting -> {
                if (_state.value.joined) {
                    _state.update { it.copy(connectionStatus = SyncPlayConnectionStatus.RECONNECTING) }
                }
            }
            is SyncPlayWsEvent.Disconnected -> {
                _state.update { it.copy(connectionStatus = SyncPlayConnectionStatus.DISCONNECTED) }
            }
            is SyncPlayWsEvent.Message -> handleWsMessage(event.message)
        }
    }

    private suspend fun handleReconnectRecovery() {
        runInitialTimeSyncBurst()
        val gid = _state.value.groupId ?: return
        val selfName = _state.value.selfUserName
        // Verify we're still listed in the group; if the server dropped our session during disconnect, rejoin.
        when (val list = executeWithAuthRetry { client.listGroups() }) {
            is SyncPlayHttpResult.Ok -> {
                val match = list.data.firstOrNull { it.groupId == gid }
                if (match == null) {
                    resetLocalGroupState()
                    onToast("Watch together group ended")
                } else {
                    val participants = match.cleanParticipants()
                    val stillIn = participants.any { it.equals(selfName, ignoreCase = true) }
                    _state.update {
                        it.copy(
                            groupName = match.groupName.ifBlank { it.groupName },
                            groupState = SyncPlayGroupState.fromWire(match.state),
                            participants = participants,
                        )
                    }
                    if (!stillIn) {
                        beginSyncEpoch(afterQueue = true)
                        executeWithAuthRetry { client.joinGroup(gid) }
                    }
                }
            }
            is SyncPlayHttpResult.Err -> {
                // Keep trying on next reconnect cycle
            }
        }
    }

    private fun handleWsMessage(msg: SyncPlayWsMessage) {
        when (msg) {
            is SyncPlayWsMessage.GroupJoined -> {
                val info = msg.group
                _state.update { cur ->
                    cur.copy(
                        joined = true,
                        busy = false,
                        connectionStatus = SyncPlayConnectionStatus.CONNECTED,
                        groupId = msg.groupId.ifBlank { info.groupId },
                        groupName = info.groupName.ifBlank { cur.groupName ?: "SyncPlay group" },
                        groupState = SyncPlayGroupState.fromWire(info.state),
                        participants = info.cleanParticipants().ifEmpty { cur.participants },
                        error = null,
                    )
                }
            }
            is SyncPlayWsMessage.GroupLeft,
            is SyncPlayWsMessage.NotInGroup,
            -> {
                if (_state.value.joined) {
                    resetLocalGroupState()
                }
            }
            is SyncPlayWsMessage.GroupDoesNotExist -> {
                resetLocalGroupState()
                _state.update { it.copy(error = "That Watch together group no longer exists.") }
            }
            is SyncPlayWsMessage.LibraryAccessDenied -> {
                _state.update { it.copy(error = "Library access denied for this group.") }
            }
            is SyncPlayWsMessage.UserJoined -> {
                _state.update { cur ->
                    val next = if (cur.participants.any { it.equals(msg.username, ignoreCase = true) }) {
                        cur.participants
                    } else {
                        cur.participants + msg.username
                    }
                    cur.copy(participants = next)
                }
                if (!msg.username.equals(_state.value.selfUserName, ignoreCase = true)) {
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

    private fun handlePlayQueue(queue: JfPlayQueueUpdate) {
        val item = queue.currentItem
        if (item == null || item.itemId.isBlank()) {
            _state.update {
                it.copy(
                    currentPlaylistItemId = null,
                    currentQueueItemId = null,
                )
            }
            return
        }

        val startPosMs = WatchPlayerHelpers.ticksToMs(queue.startPositionTicks)
        val normQueueItem = SyncPlayHelpers.normalizeItemId(item.itemId)
        val normCurrentItem = SyncPlayHelpers.normalizeItemId(currentLoadedItemId)

        beginSyncEpoch(afterQueue = true)
        activeAnchor = null
        driftController.reset()
        _state.update {
            it.copy(
                currentPlaylistItemId = item.playlistItemId.takeIf { id -> id.isNotBlank() },
                currentQueueItemId = item.itemId,
                driftSpeed = 1.0f,
            )
        }
        _commands.tryEmit(SyncPlayPlayerCommand.SetDriftSpeed(1.0f))

        reportSessionPlayingBestEffort(item.itemId, queue.startPositionTicks, isPaused = !queue.isPlaying)

        if (normQueueItem != normCurrentItem) {
            // Group is watching a different item/episode: switch player (offline if available, else stream)
            lastExoReady = false
            _commands.tryEmit(
                SyncPlayPlayerCommand.SwitchItem(
                    jellyfinItemId = item.itemId,
                    startPositionMs = startPosMs,
                    autoPlay = false,
                ),
            )
        } else {
            // Same item already loaded: seek & pause so we complete the Ready handshake cleanly
            _commands.tryEmit(SyncPlayPlayerCommand.SeekAndPause(startPosMs))
            if (lastExoReady) {
                scheduleReadyIfSettled(startPosMs)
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
                readySettleJob?.cancel()
                bufferingDebounceJob?.cancel()

                activeAnchor = SyncPlayAnchor(
                    serverEpochMs = whenServerMs,
                    positionMs = basePosMs,
                    isPlaying = true,
                )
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

    private fun scheduleReadyIfSettled(positionMs: Long) {
        val targetEpoch = syncEpoch
        readySettleJob?.cancel()
        readySettleJob = scope.launch {
            delay(120L)
            if (targetEpoch == syncEpoch && lastExoReady) {
                maybeSendReady(positionMs = positionMs, isPlaying = false)
            }
        }
    }

    private fun maybeSendReady(positionMs: Long, isPlaying: Boolean) {
        val st = _state.value
        val plId = st.currentPlaylistItemId
        if (!st.joined || plId.isNullOrBlank()) return
        val needsReady = awaitingReadyAfterQueue || awaitingReadyAfterSeek || reportedBuffering
        if (!needsReady || readySentForEpoch == syncEpoch) return

        readySentForEpoch = syncEpoch
        val wasWaitingOrPaused = awaitingReadyAfterQueue || awaitingReadyAfterSeek ||
            reportedBuffering || st.groupState == SyncPlayGroupState.WAITING
        awaitingReadyAfterQueue = false
        awaitingReadyAfterSeek = false
        reportedBuffering = false

        scope.launch {
            executeWithAuthRetry {
                client.reportReady(
                    whenUtc = timeSync.nowServerIso(),
                    positionTicks = WatchPlayerHelpers.msToTicks(positionMs.coerceAtLeast(0L)),
                    isPlaying = if (wasWaitingOrPaused) false else isPlaying,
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

    private fun resetLocalGroupState() {
        periodicSyncJob?.cancel()
        bufferingDebounceJob?.cancel()
        readySettleJob?.cancel()
        activeAnchor = null
        awaitingReadyAfterQueue = false
        awaitingReadyAfterSeek = false
        reportedBuffering = false
        sessionPlayingReportedItemId = null
        driftController.reset()
        _commands.tryEmit(SyncPlayPlayerCommand.SetDriftSpeed(1.0f))
        _state.update { cur ->
            cur.copy(
                joined = false,
                busy = false,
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
    }
}
