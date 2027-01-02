package com.neekhar.pccontrol.feature.chat

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.neekhar.pccontrol.core.network.ApiTransport
import com.neekhar.pccontrol.core.platform.PushManager
import com.neekhar.pccontrol.core.platform.PushRouteEvent
import com.neekhar.pccontrol.core.storage.AppPrefs
import com.neekhar.pccontrol.core.storage.ChatBusySendMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Collections

sealed interface ChatUiEvent {
    data class ScrollToBottom(val animated: Boolean) : ChatUiEvent
    data class ScrollToMessage(val messageId: String) : ChatUiEvent
    data class ShowToast(val message: String) : ChatUiEvent
    data object FocusComposer : ChatUiEvent
}

class ChatViewModel(
    private val repository: ChatRepository,
    private val appPrefs: AppPrefs? = null,
    private val browserHandoffRepository: BrowserHandoffRepository? = null,
    /** A member's chat has no model, usage or T3 thread controls; those endpoints return 403 for them. */
    private val isMember: Boolean = false,
) : ViewModel() {

    private val stashJson = Json { ignoreUnknownKeys = true }

    private val _uiState = MutableStateFlow(buildInitialState())
    val uiState: StateFlow<ChatUiState> = _uiState.asStateFlow()

    /**
     * Single source of truth for the Chat composer input buffer.
     *
     * Owned directly by [ChatViewModel] so IME transactions (swipe/glide typing, autocorrect,
     * composing spans) mutate [draftState] synchronously with zero async round-trip echo loops,
     * while keeping keystrokes completely isolated from [uiState] / `LazyColumn` recomposition.
     */
    val draftState: TextFieldState = TextFieldState()

    private val _events = MutableSharedFlow<ChatUiEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<ChatUiEvent> = _events.asSharedFlow()

    private val _handoffPreviews = MutableStateFlow<Map<String, ImageBitmap>>(emptyMap())
    val handoffPreviews: StateFlow<Map<String, ImageBitmap>> = _handoffPreviews.asStateFlow()

    private val handoffInputQueue = Channel<Pair<String, List<BrowserHandoffInputEvent>>>(capacity = 64)
    private var handoffPreviewJob: Job? = null
    private var handoffPreviewTargetId: String? = null

    private val optimisticSteeredIds: MutableSet<String> =
        Collections.synchronizedSet(HashSet())

    @Volatile
    private var isForeground: Boolean = false

    @Volatile
    private var isNearBottom: Boolean = true

    @Volatile
    private var pendingScrollToBottomOnResume: Boolean = false

    private var sseJob: Job? = null
    private var refreshMessagesJob: Job? = null
    private var refreshMessagesSeq: Long = 0L
    private var lastRefreshPreferDelta: Boolean = true
    private var pauseGraceJob: Job? = null
    private var pollJob: Job? = null
    private var pendingQueuePollJob: Job? = null
    private var persistJob: Job? = null
    private var deltaFlushJob: Job? = null
    private var pendingDeltaEvent: ChatSseEvent.Delta? = null
    private var lastDeltaEmitMs: Long = 0L
    private var lastDeltaMessageId: String? = null
    private var searchJob: Job? = null
    private var searchJumpJob: Job? = null
    private var agentSettingsJob: Job? = null
    private var lastServerSearchQuery: String = ""
    private var lastServerSearchMatches: List<ChatSearchMatchItem> = emptyList()
    private val sendMutex = Mutex()
    private val modelApplyMutex = Mutex()
    private var pendingModelApplies: Int = 0
    private var lastAgentSettingsFetchMs: Long = repository.getAgentSettingsCacheTimestamp() ?: 0L
    private var lastAgentUsageFetchMs: Long = repository.getAgentUsageCacheTimestamp() ?: 0L
    private var lastPrewarmMs: Long = 0L
    private var pendingVisitLastSeenId: String? = repository.loadLastSeenMessageId()

    init {
        viewModelScope.launch {
            repository.backgroundSyncEvents.collect { event ->
                onBackgroundSyncEvent(event)
            }
        }
        viewModelScope.launch {
            PushManager.incomingEvents.collect { pushEv ->
                when (pushEv) {
                    is PushRouteEvent.BrowserHandoff,
                    is PushRouteEvent.BrowserHandoffDismiss,
                    -> refreshBrowserHandoffs()
                    else -> Unit
                }
            }
        }
        viewModelScope.launch {
            for ((handoffId, events) in handoffInputQueue) {
                runCatching { browserHandoffRepository?.sendInput(handoffId, events) }
            }
        }
        appPrefs?.let { prefs ->
            viewModelScope.launch {
                prefs.chatStashedDraftsJson.collect { raw ->
                    val decoded = decodeStashedDrafts(raw)
                    _uiState.update { state ->
                        if (state.stashedDrafts == decoded) state else state.copy(stashedDrafts = decoded)
                    }
                }
            }
            viewModelScope.launch {
                prefs.chatBusySendMode.collect { mode ->
                    _uiState.update { state ->
                        if (state.busySendMode == mode) state else state.copy(busySendMode = mode)
                    }
                }
            }
        }
    }

    private fun decodeStashedDrafts(raw: String): List<StashedDraft> {
        if (raw.isBlank()) return emptyList()
        return runCatching { stashJson.decodeFromString<List<StashedDraft>>(raw) }
            .getOrDefault(emptyList())
            .filter { it.text.isNotBlank() }
            .take(MAX_STASHED_DRAFTS)
    }

    private fun latestSettledMessageId(messages: List<ChatMessage>): String? =
        messages.lastOrNull { !it.optimistic && !it.isPending && !it.isStreaming && !it.isSystem }?.id

    private fun computeNewDividerAnchor(messages: List<ChatMessage>, lastSeenId: String?): String? {
        if (lastSeenId.isNullOrBlank() || messages.isEmpty()) return null
        val seenIdx = messages.indexOfFirst { it.id == lastSeenId }
        if (seenIdx < 0 || seenIdx >= messages.lastIndex) return null
        val hasNewAssistant = messages
            .subList(seenIdx + 1, messages.size)
            .any { it.isAssistant && !it.isPending && !it.isStreaming }
        return if (hasNewAssistant) lastSeenId else null
    }

    private fun buildInitialState(): ChatUiState {
        val cached = repository.loadCachedChatState()
        val bgSnap = repository.freshBackgroundSnapshot()
        val cachedPending = if (bgSnap?.pendingInputs == null) repository.loadCachedPendingInputs() else null
        val cachedSettings = if (isMember) null else repository.loadCachedAgentSettings()
        val cachedUsage = if (isMember) null else repository.loadCachedAgentUsage()
        val initialStash = appPrefs?.current?.value?.chatStashedDraftsJson?.let { decodeStashedDrafts(it) }.orEmpty()
        val initialBusySendMode = appPrefs?.current?.value?.chatBusySendMode ?: ChatBusySendMode.QUEUE
        val initialMessages = cached?.messages.orEmpty()
        val initialEngine = if (isMember) {
            ChatEngines.ASSISTANT
        } else {
            ChatEngines.normalize(bgSnap?.engine ?: cached?.engine)
        }
        val initialRunning = bgSnap?.running ?: false
        val initialPendingInputs = bgSnap?.pendingInputs ?: cachedPending?.inputs.orEmpty()
        val initialBgTasks = when {
            !initialRunning -> emptyList()
            bgSnap != null -> bgSnap.backgroundTasks
            else -> cachedPending?.backgroundTasks.orEmpty()
        }
        val initialDivider = computeNewDividerAnchor(initialMessages, repository.loadLastSeenMessageId())
        return ChatUiState(
            messages = initialMessages,
            deletedIds = cached?.deletedIds.orEmpty(),
            queuedIds = if (initialRunning) bgSnap?.queuedIds.orEmpty() else emptySet(),
            engine = initialEngine,
            hasMore = cached?.hasMore ?: false,
            running = initialRunning,
            busyKind = if (initialRunning) bgSnap?.busyKind else null,
            busyReason = if (initialRunning) bgSnap?.busyReason else null,
            busySince = if (initialRunning) bgSnap?.busySince else null,
            backgroundTasks = initialBgTasks,
            lastSeenRecentTs = repository.lastSeenRecentTs(),
            activeProgress = if (initialRunning) bgSnap?.activeProgress else null,
            loadingInitial = cached == null,
            agentSettings = cachedSettings,
            agentUsage = cachedUsage,
            newDividerAfterMessageId = initialDivider,
            pendingRequests = initialPendingInputs,
            stashedDrafts = initialStash,
            busySendMode = initialBusySendMode,
        )
    }

    private fun onBackgroundSyncEvent(event: ChatBackgroundSyncEvent) {
        // Repository already persisted the fresher snapshot to LocalCache; cancel any stale debounced write.
        persistJob?.cancel()
        persistJob = null
        cancelPendingDeltaFlush()

        val prev = _uiState.value
        val prevLastId = prev.messages.lastOrNull()?.id
        val prevCount = prev.messages.size

        val updated = when (event) {
            is ChatBackgroundSyncEvent.PushSeed -> {
                ChatReducer.onPushSeed(
                    state = prev,
                    seed = event.message,
                    running = event.running,
                )
            }

            is ChatBackgroundSyncEvent.AuthoritativeSync -> {
                val loaded = ChatReducer.onMessagesLoaded(
                    state = prev,
                    response = event.response,
                    optimisticSteeredIds = snapshotSteeredIds(),
                )
                val pending = event.pendingInputs
                if (pending != null) {
                    ChatReducer.onPendingInputs(loaded, pending.inputs, pending.backgroundTasks)
                } else {
                    loaded
                }
            }

            is ChatBackgroundSyncEvent.PendingInputsSync -> {
                ChatReducer.onPendingInputs(
                    prev,
                    event.pendingInputs.inputs,
                    event.pendingInputs.backgroundTasks,
                )
            }
        }

        val dividerAnchor = updated.newDividerAfterMessageId
            ?: computeNewDividerAnchor(updated.messages, pendingVisitLastSeenId)
        val next = if (dividerAnchor != updated.newDividerAfterMessageId) {
            updated.copy(newDividerAfterMessageId = dividerAnchor)
        } else {
            updated
        }
        if (isForeground) {
            if (dividerAnchor != null) {
                pendingVisitLastSeenId = null
            } else {
                latestSettledMessageId(next.messages)?.let { id ->
                    viewModelScope.launch { repository.saveLastSeenMessageIdAsync(id) }
                }
            }
        }

        _uiState.value = next

        val tailAdvanced = next.messages.size > prevCount ||
            (next.messages.isNotEmpty() && next.messages.last().id != prevLastId)
        if (tailAdvanced) {
            if (isForeground) {
                if (isNearBottom) {
                    _events.tryEmit(ChatUiEvent.ScrollToBottom(animated = true))
                }
            } else if (isNearBottom) {
                pendingScrollToBottomOnResume = true
            }
        }
        if (isForeground) {
            updatePollingLoop()
            updatePendingQueuePollingLoop()
        }
    }

    // ---------------------------------------------------------------- Foreground & lifecycle

    fun setForeground(visible: Boolean) {
        if (isForeground == visible) return
        isForeground = visible
        if (visible) {
            pauseGraceJob?.cancel()
            pauseGraceJob = null
            pendingVisitLastSeenId = repository.loadLastSeenMessageId()
            if (pendingScrollToBottomOnResume) {
                pendingScrollToBottomOnResume = false
                if (_uiState.value.messages.isNotEmpty()) {
                    _events.tryEmit(ChatUiEvent.ScrollToBottom(animated = false))
                }
            }
            triggerPrewarm()
            val hasAuthoritativeMessages = ChatLogic.latestAuthoritativeMessageId(_uiState.value.messages) != null
            refreshMessages(silent = true, preferDelta = hasAuthoritativeMessages)
            refreshAgentSettings(force = false)
            refreshAgentUsage(force = false)
            refreshPendingRequestsAndQueue()
            refreshBrowserHandoffs()
            if (sseJob?.isActive != true) {
                startSseStream()
            }
            updatePollingLoop()
            updatePendingQueuePollingLoop()
        } else {
            latestSettledMessageId(_uiState.value.messages)?.let { latestId ->
                pendingVisitLastSeenId = latestId
                viewModelScope.launch { repository.saveLastSeenMessageIdAsync(latestId) }
            }
            if (_uiState.value.newDividerAfterMessageId != null) {
                _uiState.update { it.copy(newDividerAfterMessageId = null) }
            }
            pollJob?.cancel()
            pollJob = null
            pendingQueuePollJob?.cancel()
            pendingQueuePollJob = null
            pauseGraceJob?.cancel()
            pauseGraceJob = viewModelScope.launch {
                delay(PAUSE_SSE_GRACE_MS)
                if (!isForeground) {
                    sseJob?.cancel()
                    sseJob = null
                    _uiState.update { it.copy(sseConnected = false) }
                }
            }
        }
    }

    /**
     * The shell switched to another account's chat. Stops this one's stream and pending cache write at once,
     * so it cannot reconnect with the new account's credentials.
     */
    fun onSessionEnded() {
        setForeground(false)
        pauseGraceJob?.cancel()
        pauseGraceJob = null
        sseJob?.cancel()
        sseJob = null
        refreshMessagesJob?.cancel()
        persistJob?.cancel()
        _uiState.update { it.copy(sseConnected = false) }
    }

    fun triggerPrewarm() {
        val now = System.currentTimeMillis()
        if (now - lastPrewarmMs < PREWARM_THROTTLE_MS) return
        lastPrewarmMs = now
        viewModelScope.launch {
            repository.prewarmChat()
        }
    }

    /**
     * Called when the user explicitly taps a PC Control Chat push notification (`pccontrol://chat`).
     * Ensures the list snaps cleanly to the latest message and kicks a silent reconciliation sync
     * without blanking or flashing the already-hydrated timeline.
     */
    fun onNotificationTapped() {
        if (isForeground) {
            if (_uiState.value.messages.isNotEmpty()) {
                _events.tryEmit(ChatUiEvent.ScrollToBottom(animated = false))
            }
            val hasAuthoritativeMessages = ChatLogic.latestAuthoritativeMessageId(_uiState.value.messages) != null
            refreshMessages(silent = true, preferDelta = hasAuthoritativeMessages)
            refreshPendingRequestsAndQueue()
            refreshBrowserHandoffs()
        } else {
            pendingScrollToBottomOnResume = true
        }
    }

    fun onPushReceived(
        pushId: String,
        chatMsgId: String? = null,
        isPendingInput: Boolean = false,
    ) {
        if (pushId.startsWith("ota-trigger-")) return
        if (isPendingInput) {
            refreshPendingRequestsAndQueue()
        }
        val alreadyAuthoritative = !chatMsgId.isNullOrBlank() && _uiState.value.messages.any {
            it.id == chatMsgId && !it.optimistic && !it.isStreaming && !it.pushSeeded
        }
        if (!alreadyAuthoritative) {
            refreshMessages(silent = true, preferDelta = true)
        }
    }

    fun onNearBottomChanged(nearBottom: Boolean) {
        isNearBottom = nearBottom
        if (nearBottom && _uiState.value.unreadCount > 0) {
            _uiState.update { it.copy(unreadCount = 0) }
        }
    }

    val activeTransport: StateFlow<ApiTransport>
        get() = repository.activeTransport

    val downloadScope: CoroutineScope
        get() = viewModelScope

    fun resolveAttachmentSource(url: String): ChatAttachmentSource =
        repository.resolveAttachmentSource(url)

    fun resolveCloudflareAttachmentSource(url: String): ChatAttachmentSource? =
        repository.resolveCloudflareAttachmentSource(url)

    fun reportTailscaleStreamingFailure() {
        repository.reportTailscaleStreamingFailure()
    }

    // ---------------------------------------------------------------- SSE & fallback polling

    /** Immediately cancels SSE backoff and re-establishes the live stream + reconciles state. */
    fun reconnectNow() {
        startSseStream()
        val hasAuthoritativeMessages = ChatLogic.latestAuthoritativeMessageId(_uiState.value.messages) != null
        refreshMessages(silent = true, preferDelta = hasAuthoritativeMessages)
        refreshPendingRequestsAndQueue()
        refreshBrowserHandoffs()
    }

    private fun startSseStream() {
        sseJob?.cancel()
        sseJob = viewModelScope.launch {
            var hasConnectedOnce = false
            repository.observeChatEvents().collect { item ->
                when (item) {
                    is ChatEventStreamItem.ConnectionChanged -> {
                        _uiState.update { it.copy(sseConnected = item.connected) }
                        if (item.connected) {
                            hasConnectedOnce = true
                        }
                        updatePollingLoop()
                        updatePendingQueuePollingLoop()
                    }

                    is ChatEventStreamItem.Event -> {
                        val ev = item.event
                        if (ev is ChatSseEvent.Delta) {
                            handleDeltaEvent(ev)
                        } else {
                            cancelPendingDeltaFlush()
                            val wasRunning = _uiState.value.running
                            val steeredSnapshot = snapshotSteeredIds()
                            val next = ChatReducer.onSseEvent(
                                state = _uiState.value,
                                event = ev,
                                optimisticSteeredIds = steeredSnapshot,
                                isNearBottom = isNearBottom,
                            )
                            _uiState.value = next
                            persistIfRelevant(ev, next)
                            if (ev is ChatSseEvent.Snapshot && hasConnectedOnce && ev.replayGap) {
                                refreshMessages(silent = true, preferDelta = true)
                            }
                            if (wasRunning != next.running) {
                                refreshPendingRequestsAndQueue()
                                if (!next.running) {
                                    refreshAgentUsage(force = false)
                                }
                            }
                            updatePollingLoop()
                            updatePendingQueuePollingLoop()
                        }
                    }
                }
            }
        }
    }

    private fun handleDeltaEvent(event: ChatSseEvent.Delta) {
        val now = System.currentTimeMillis()
        val isFirstForMessage = lastDeltaMessageId != event.id
        if (isFirstForMessage || (now - lastDeltaEmitMs) >= DELTA_UI_BATCH_MS) {
            deltaFlushJob?.cancel()
            deltaFlushJob = null
            pendingDeltaEvent = null
            lastDeltaEmitMs = now
            lastDeltaMessageId = event.id
            applyDeltaNow(event)
            return
        }
        pendingDeltaEvent = event
        if (deltaFlushJob?.isActive != true) {
            val waitMs = (DELTA_UI_BATCH_MS - (now - lastDeltaEmitMs)).coerceAtLeast(16L)
            deltaFlushJob = viewModelScope.launch {
                delay(waitMs)
                val latest = pendingDeltaEvent
                pendingDeltaEvent = null
                deltaFlushJob = null
                if (latest != null) {
                    lastDeltaEmitMs = System.currentTimeMillis()
                    lastDeltaMessageId = latest.id
                    applyDeltaNow(latest)
                }
            }
        }
    }

    private fun cancelPendingDeltaFlush() {
        deltaFlushJob?.cancel()
        deltaFlushJob = null
        pendingDeltaEvent = null
    }

    private fun applyDeltaNow(event: ChatSseEvent.Delta) {
        val next = ChatReducer.onSseEvent(
            state = _uiState.value,
            event = event,
            optimisticSteeredIds = snapshotSteeredIds(),
            isNearBottom = isNearBottom,
        )
        _uiState.value = next
    }

    private fun schedulePersistChatState(messages: List<ChatMessage>, engine: String, hasMore: Boolean) {
        persistJob?.cancel()
        val redactedClientIds = _uiState.value.redactedSecretClientIds
        val safeMessages = if (redactedClientIds.isEmpty()) {
            messages
        } else {
            messages.map { m ->
                if (m.isUser && m.clientId != null && m.clientId in redactedClientIds) {
                    m.copy(text = "•••••••• (submitted securely)")
                } else {
                    m
                }
            }
        }
        persistJob = viewModelScope.launch {
            delay(CACHE_PERSIST_DEBOUNCE_MS)
            repository.saveCachedChatStateAsync(safeMessages, engine, hasMore)
        }
    }

    private fun persistIfRelevant(event: ChatSseEvent, state: ChatUiState) {
        when (event) {
            is ChatSseEvent.Message,
            is ChatSseEvent.Snapshot,
            is ChatSseEvent.MessageDeleted,
            is ChatSseEvent.MessageReaction,
            is ChatSseEvent.State,
            -> schedulePersistChatState(state.messages, state.engine, state.hasMore)

            is ChatSseEvent.Progress,
            is ChatSseEvent.Delta,
            is ChatSseEvent.Threads,
            is ChatSseEvent.PendingInputs,
            is ChatSseEvent.Queue,
            is ChatSseEvent.BrowserHandoff,
            -> Unit
        }
    }

    private fun updatePollingLoop() {
        val s = _uiState.value
        val shouldPoll = ChatLogic.shouldPollChat(
            messages = s.messages,
            running = s.running,
            isForeground = isForeground,
            sseConnected = s.sseConnected,
        )
        if (!shouldPoll) {
            pollJob?.cancel()
            pollJob = null
            return
        }
        if (pollJob?.isActive == true) return
        pollJob = viewModelScope.launch {
            var delayMs = DISCONNECTED_POLL_MS
            while (isActive) {
                val cur = _uiState.value
                if (!ChatLogic.shouldPollChat(cur.messages, cur.running, isForeground, sseConnected = cur.sseConnected)) {
                    break
                }
                delay(delayMs)
                if (!isActive || !isForeground || _uiState.value.sseConnected) break
                refreshMessages(silent = true, preferDelta = true)
                delayMs = (delayMs * 2L).coerceAtMost(DISCONNECTED_POLL_MAX_MS)
            }
        }
    }

    private fun snapshotSteeredIds(): Set<String> = synchronized(optimisticSteeredIds) {
        optimisticSteeredIds.toHashSet()
    }

    // ---------------------------------------------------------------- Messages loading & pagination

    fun refreshMessages(silent: Boolean = false, preferDelta: Boolean = false) {
        val effectivePreferDelta = preferDelta && !(refreshMessagesJob?.isActive == true && !lastRefreshPreferDelta)
        lastRefreshPreferDelta = effectivePreferDelta
        val seq = ++refreshMessagesSeq
        refreshMessagesJob?.cancel()
        refreshMessagesJob = viewModelScope.launch {
            if (!silent) {
                _uiState.update { it.copy(error = null) }
            }
            try {
                val afterId = if (effectivePreferDelta) {
                    ChatLogic.latestAuthoritativeMessageId(_uiState.value.messages)
                } else {
                    null
                }
                val res = repository.fetchMessages(
                    before = null,
                    limit = 50,
                    after = afterId,
                    compact = afterId == null,
                )
                if (seq != refreshMessagesSeq) return@launch
                val loaded = ChatReducer.onMessagesLoaded(
                    state = _uiState.value,
                    response = res,
                    optimisticSteeredIds = snapshotSteeredIds(),
                )
                val dividerAnchor = loaded.newDividerAfterMessageId
                    ?: computeNewDividerAnchor(loaded.messages, pendingVisitLastSeenId)
                val next = if (dividerAnchor != loaded.newDividerAfterMessageId) {
                    loaded.copy(newDividerAfterMessageId = dividerAnchor)
                } else {
                    loaded
                }
                _uiState.value = next
                schedulePersistChatState(next.messages, next.engine, next.hasMore)
                updatePollingLoop()
                updatePendingQueuePollingLoop()
                if (dividerAnchor != null) {
                    pendingVisitLastSeenId = null
                } else {
                    latestSettledMessageId(next.messages)?.let { repository.saveLastSeenMessageIdAsync(it) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (seq != refreshMessagesSeq) return@launch
                _uiState.update {
                    it.copy(
                        loadingInitial = false,
                        error = e.message ?: "Failed to load messages",
                    )
                }
            }
        }
    }

    fun loadOlderMessages() {
        val state = _uiState.value
        if (state.loadingOlder || !state.hasMore || state.messages.isEmpty()) return
        val oldest = state.messages.firstOrNull() ?: return
        if (oldest.optimistic) return

        viewModelScope.launch {
            _uiState.update { it.copy(loadingOlder = true) }
            try {
                val res = repository.fetchMessages(before = oldest.id, limit = 50)
                _uiState.update { cur ->
                    ChatReducer.onOlderMessagesLoaded(cur, res.messages, res.hasMore, res.deletedIds, res.messageReactions)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        loadingOlder = false,
                        error = e.message ?: "Failed to load older messages",
                    )
                }
            }
        }
    }

    // ---------------------------------------------------------------- Composer state & sending

    /** Programmatically replace the composer draft (templates, share/drop, edit, rollback). */
    fun setDraftText(nextDraft: String) {
        val wasEmpty = draftState.text.isEmpty()
        if (nextDraft.isEmpty()) {
            draftState.clearText()
        } else {
            draftState.setTextAndPlaceCursorAtEnd(nextDraft)
        }
        if (wasEmpty && nextDraft.isNotBlank()) {
            triggerPrewarm()
        }
    }

    /** Surfaces [message] in the composer's existing error banner (e.g. skipped shared files). */
    fun showError(message: String) {
        _uiState.update { it.copy(error = message) }
    }

    fun dismissError() {
        _uiState.update { it.copy(error = null) }
    }

    fun removeAttachment(id: String) {
        _uiState.update { state ->
            state.copy(pendingAttachments = state.pendingAttachments.filterNot { it.id == id })
        }
    }

    fun attachJob(job: ChatJobAttachment) {
        _uiState.update { state -> ChatReducer.onAttachJob(state, job, requestFocus = true) }
        _events.tryEmit(ChatUiEvent.FocusComposer)
    }

    fun removeJobAttachment(profile: String, jobId: Long) {
        _uiState.update { state -> ChatReducer.onRemoveJobAttachment(state, profile, jobId) }
    }

    fun consumePendingComposerFocus() {
        _uiState.update { state ->
            if (!state.pendingFocusComposer) state else state.copy(pendingFocusComposer = false)
        }
    }

    fun uploadFiles(files: List<PickedLocalFile>) {
        if (files.isEmpty()) return
        val currentState = _uiState.value
        val slots = MAX_ATTACHMENTS - (currentState.pendingAttachments.size + currentState.uploadingCount)
        if (slots <= 0) {
            _uiState.update { it.copy(error = "Up to $MAX_ATTACHMENTS attachments per message.") }
            return
        }
        val batch = files.take(slots)
        val overflowError = if (files.size > slots) "Up to $MAX_ATTACHMENTS attachments per message." else null
        _uiState.update {
            it.copy(
                uploadingCount = it.uploadingCount + batch.size,
                error = overflowError,
            )
        }
        viewModelScope.launch {
            coroutineScope {
                batch.map { file ->
                    async {
                        try {
                            val uploaded = repository.uploadAttachment(file)
                            _uiState.update { state ->
                                val nextAtts = if (state.pendingAttachments.size < MAX_ATTACHMENTS) {
                                    state.pendingAttachments + uploaded
                                } else {
                                    state.pendingAttachments
                                }
                                state.copy(
                                    pendingAttachments = nextAtts,
                                    uploadingCount = (state.uploadingCount - 1).coerceAtLeast(0),
                                )
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            _uiState.update { state ->
                                state.copy(
                                    uploadingCount = (state.uploadingCount - 1).coerceAtLeast(0),
                                    error = e.message ?: "Failed to upload ${file.name}",
                                )
                            }
                        }
                    }
                }.awaitAll()
            }
        }
    }

    private fun formatCitationsPrefix(citations: List<QuotedCitation>): String {
        if (citations.isEmpty()) return ""
        return citations.joinToString("\n\n") { c ->
            val lines = c.excerpt.trim().lines().joinToString("\n") { "> $it" }
            lines
        }
    }

    fun sendCurrentDraft(busyModeOverride: ChatBusySendMode? = null) {
        val state = _uiState.value
        val currentDraft = draftState.text.toString()
        val citations = state.quotedCitations
        val pendingJobs = state.pendingJobAttachments
        if (
            (currentDraft.isBlank() && state.pendingAttachments.isEmpty() && pendingJobs.isEmpty() && citations.isEmpty()) ||
            state.uploadingCount > 0
        ) {
            return
        }
        val composedText = if (citations.isEmpty()) {
            currentDraft
        } else {
            val prefix = formatCitationsPrefix(citations)
            val body = currentDraft.trim()
            if (body.isEmpty()) prefix else "$prefix\n\n$body"
        }
        val effectiveBusyMode = if (state.canQueueMessages) {
            busyModeOverride ?: state.busySendMode
        } else {
            null
        }
        val isAlternateBusyAction = busyModeOverride != null && busyModeOverride != state.busySendMode
        sendMessagePayload(
            text = composedText,
            attachments = state.pendingAttachments,
            jobAttachments = pendingJobs,
            clearComposer = true,
            replyTo = state.replyTo,
            restoreEditOnError = state.editingState,
            replaceQueuedMessageId = state.editingQueuedMessageId,
            restoreDraftOverride = currentDraft,
            restoreCitationsOnError = citations,
            busyMode = effectiveBusyMode,
            isAlternateBusyAction = isAlternateBusyAction,
        )
    }

    fun addQuotedCitation(msg: ChatMessage, excerpt: String) {
        val clean = excerpt.trim()
        if (clean.isEmpty()) return
        val clipped = if (clean.length > 600) clean.substring(0, 599) + "…" else clean
        val sender = when {
            msg.isUser -> "You"
            msg.isSystem -> "System"
            else -> ChatLogic.formatEngineLabel(msg.engine)
        }
        val citation = QuotedCitation(
            id = "cit-${System.currentTimeMillis()}-${clipped.hashCode()}",
            messageId = msg.id,
            senderLabel = sender,
            excerpt = clipped,
        )
        _uiState.update { state ->
            val deduped = state.quotedCitations.filterNot {
                it.messageId == msg.id && it.excerpt == clipped
            }
            state.copy(quotedCitations = (deduped + citation).takeLast(4))
        }
        _events.tryEmit(ChatUiEvent.FocusComposer)
    }

    fun removeQuotedCitation(citationId: String) {
        _uiState.update { state ->
            state.copy(quotedCitations = state.quotedCitations.filterNot { it.id == citationId })
        }
    }

    fun clearQuotedCitations() {
        _uiState.update { it.copy(quotedCitations = emptyList()) }
    }

    fun resendMessage(msg: ChatMessage) {
        sendMessagePayload(
            text = msg.text,
            attachments = msg.attachments.orEmpty(),
            jobAttachments = msg.jobAttachments.orEmpty(),
            clearComposer = false,
            replyTo = null,
            restoreEditOnError = null,
        )
    }

    fun retryAssistantError(msg: ChatMessage) {
        val state = _uiState.value
        val idx = state.messages.indexOfFirst { it.id == msg.id }
        if (idx < 0) return
        val userMsg = ChatLogic.findPrecedingUserMessage(state.messages, idx) ?: return
        sendMessagePayload(
            text = userMsg.text,
            attachments = userMsg.attachments.orEmpty(),
            jobAttachments = userMsg.jobAttachments.orEmpty(),
            clearComposer = false,
            replyTo = null,
            restoreEditOnError = null,
        )
    }

    private fun sendMessagePayload(
        text: String,
        attachments: List<ChatAttachment>,
        clearComposer: Boolean,
        replyTo: ChatReplyRef?,
        restoreEditOnError: EditingMessageState?,
        replaceQueuedMessageId: String? = null,
        restoreDraftOverride: String? = null,
        restoreCitationsOnError: List<QuotedCitation> = emptyList(),
        jobAttachments: List<ChatJobAttachment> = emptyList(),
        busyMode: ChatBusySendMode? = null,
        isAlternateBusyAction: Boolean = false,
    ) {
        val trimmed = text.trim()
        if (trimmed.isEmpty() && attachments.isEmpty() && jobAttachments.isEmpty()) return

        val clientId = ChatLogic.makeClientId()
        val currentState = _uiState.value
        val maxExistingTs = currentState.messages.maxOfOrNull { it.createdAt } ?: 0.0
        val nowSec = maxOf(System.currentTimeMillis() / 1000.0, maxExistingTs + 0.001)
        val wasRunning = currentState.running
        val willSteer = currentState.canQueueMessages && busyMode == ChatBusySendMode.STEER
        val willQueue = currentState.canQueueMessages && !willSteer
        val optUser = ChatMessage(
            id = "opt-u-$clientId",
            role = ChatRoles.USER,
            engine = currentState.engine,
            text = trimmed,
            createdAt = nowSec,
            status = ChatStatuses.DONE,
            clientId = clientId,
            replyTo = replyTo?.toJsonObject(),
            attachments = attachments.takeIf { it.isNotEmpty() },
            jobAttachments = jobAttachments.takeIf { it.isNotEmpty() },
            optimistic = true,
            queued = willQueue,
            steered = willSteer,
        )

        isNearBottom = true
        if (clearComposer) {
            draftState.clearText()
        }
        _uiState.update { ChatReducer.onOptimisticSend(it, optUser, clearComposer) }
        _events.tryEmit(ChatUiEvent.ScrollToBottom(animated = true))

        viewModelScope.launch {
            sendMutex.withLock {
                try {
                    if (!replaceQueuedMessageId.isNullOrBlank()) {
                        try {
                            val delRes = repository.deleteQueuedMessage(replaceQueuedMessageId, keepAttachments = true)
                            _uiState.update { cur ->
                                ChatReducer.onMessageDeleted(
                                    state = cur,
                                    deletedId = replaceQueuedMessageId,
                                    serverQueuedIds = delRes.queuedIds,
                                    serverRunning = delRes.running,
                                )
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            // Original may have already started running; continue sending the edited text.
                        }
                    }
                    val res = repository.sendMessage(
                        text = trimmed,
                        clientId = clientId,
                        attachments = attachments,
                        jobAttachments = jobAttachments,
                        replyToId = replyTo?.id,
                        mode = if (willSteer) ChatBusySendMode.STEER.storageValue else null,
                    )
                    val next = ChatReducer.onSendSuccess(
                        state = _uiState.value,
                        optUserId = optUser.id,
                        response = res,
                        optimisticSteeredIds = snapshotSteeredIds(),
                    )
                    _uiState.value = next
                    schedulePersistChatState(next.messages, next.engine, next.hasMore)
                    if (willSteer) {
                        if (res.userMessage.steered) {
                            _events.tryEmit(ChatUiEvent.ShowToast("Steering active turn"))
                        } else if (res.userMessage.queued && res.userMessage.id.isNotBlank()) {
                            // Fallback for servers that do not yet accept mode="steer" on /chat/send.
                            steerQueuedMessage(res.userMessage)
                        }
                    } else if (isAlternateBusyAction && res.userMessage.queued) {
                        _events.tryEmit(ChatUiEvent.ShowToast("Queued follow-up"))
                    }
                    updatePollingLoop()
                    updatePendingQueuePollingLoop()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val draftToRestore = restoreDraftOverride ?: trimmed
                    val shouldRestoreDraft = clearComposer && draftState.text.isBlank()
                    if (shouldRestoreDraft) {
                        setDraftText(draftToRestore)
                    }
                    _uiState.update { cur ->
                        ChatReducer.onSendFailure(
                            state = cur,
                            optUserId = optUser.id,
                            wasRunning = wasRunning,
                            restoreComposer = shouldRestoreDraft,
                            restoreDraft = draftToRestore,
                            restoreAttachments = attachments,
                            restoreEdit = restoreEditOnError,
                            restoreReply = replyTo,
                            error = e.message ?: "Failed to send message",
                            restoreEditingQueuedId = replaceQueuedMessageId,
                            restoreCitations = restoreCitationsOnError,
                            restoreJobAttachments = jobAttachments,
                        )
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- Message deletion

    fun deleteMessage(msg: ChatMessage) {
        if (!msg.canDelete) return
        viewModelScope.launch {
            try {
                repository.deleteMessage(msg.id)
                _uiState.update { ChatReducer.onMessageDeleted(it, msg.id) }
                updatePollingLoop()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _events.tryEmit(ChatUiEvent.ShowToast(e.message ?: "Could not delete message"))
                refreshMessages(silent = true, preferDelta = true)
            }
        }
    }

    // ---------------------------------------------------------------- Reactions (visual only, never wake the agent)

    /** Latest tap number per message; only the newest reply may settle a message's reactions. */
    private val reactionOps = HashMap<String, Int>()

    fun toggleReaction(msg: ChatMessage, emoji: String) {
        if (!msg.canReact) return
        val cur = _uiState.value
        val base = cur.pendingReactions[msg.id]
            ?: cur.messages.firstOrNull { it.id == msg.id }?.reactions
            ?: return
        val next = ChatLogic.toggledReactions(base, emoji)
        val op = (reactionOps[msg.id] ?: 0) + 1
        reactionOps[msg.id] = op
        _uiState.update { ChatReducer.onReactionToggled(it, msg.id, next) }
        viewModelScope.launch {
            val settled = try {
                repository.setReaction(msg.id, emoji, active = emoji in next).reactions
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (reactionOps[msg.id] == op) {
                    _events.tryEmit(ChatUiEvent.ShowToast(e.message ?: "Could not save reaction"))
                }
                base
            }
            if (reactionOps[msg.id] != op) return@launch
            reactionOps.remove(msg.id)
            val updated = _uiState.updateAndGet { ChatReducer.onReactionSettled(it, msg.id, settled) }
            schedulePersistChatState(updated.messages, updated.engine, updated.hasMore)
        }
    }

    fun deleteQueuedMessage(msg: ChatMessage) {
        if (msg.id.isBlank() || msg.optimistic) return
        viewModelScope.launch {
            try {
                val res = repository.deleteQueuedMessage(msg.id)
                val next = ChatReducer.onMessageDeleted(
                    state = _uiState.value,
                    deletedId = msg.id,
                    serverQueuedIds = res.queuedIds,
                    serverRunning = res.running,
                )
                _uiState.value = next
                schedulePersistChatState(next.messages, next.engine, next.hasMore)
                _events.tryEmit(ChatUiEvent.ShowToast("Deleted queued message"))
                updatePollingLoop()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(error = e.message ?: "Could not delete queued message") }
                refreshMessages(silent = true, preferDelta = true)
            }
        }
    }

    // ---------------------------------------------------------------- Queued message steering ("Send now")

    fun steerQueuedMessage(msg: ChatMessage) {
        if (msg.id.isBlank() || msg.optimistic) return
        if (!optimisticSteeredIds.add(msg.id)) return

        val afterTap = ChatReducer.onOptimisticSteer(_uiState.value, msg.id)
        _uiState.value = afterTap
        schedulePersistChatState(afterTap.messages, afterTap.engine, afterTap.hasMore)

        viewModelScope.launch {
            try {
                val res = repository.steerMessage(msg.id)
                optimisticSteeredIds.remove(msg.id)
                val next = ChatReducer.onSteerSuccess(
                    state = _uiState.value,
                    response = res,
                    optimisticSteeredIds = snapshotSteeredIds(),
                )
                _uiState.value = next
                schedulePersistChatState(next.messages, next.engine, next.hasMore)
                if (res.steered || res.status == "steered") {
                    _events.tryEmit(ChatUiEvent.ShowToast("Steering active turn"))
                }
                updatePollingLoop()
                updatePendingQueuePollingLoop()
                refreshPendingRequestsAndQueue()
            } catch (e: CancellationException) {
                optimisticSteeredIds.remove(msg.id)
                throw e
            } catch (e: Exception) {
                optimisticSteeredIds.remove(msg.id)
                val errBody = (e as? ChatApiException)?.let { repository.parseSteerErrorBody(it.rawBody) }
                val errMsg = e.message ?: "Failed to steer message"
                val next = ChatReducer.onSteerFailure(
                    state = _uiState.value,
                    messageId = msg.id,
                    fallbackUserMessage = errBody?.userMessage,
                    serverRunning = errBody?.running,
                    error = errMsg,
                    optimisticSteeredIds = snapshotSteeredIds(),
                )
                _uiState.value = next
                schedulePersistChatState(next.messages, next.engine, next.hasMore)
                _events.tryEmit(ChatUiEvent.ShowToast(errMsg))
                refreshMessages(silent = true, preferDelta = true)
            }
        }
    }

    // ---------------------------------------------------------------- Reply, Edit & Quote Jump

    fun startReply(msg: ChatMessage) {
        val prevEdit = _uiState.value.editingState
        if (prevEdit != null) {
            setDraftText(prevEdit.previousDraft)
        }
        _uiState.update { state ->
            val edit = state.editingState
            state.copy(
                pendingAttachments = edit?.previousAttachments ?: state.pendingAttachments,
                pendingJobAttachments = edit?.previousJobAttachments ?: state.pendingJobAttachments,
                editingState = null,
                editingQueuedMessageId = null,
                replyTo = ChatLogic.buildReplyRef(msg),
            )
        }
        _events.tryEmit(ChatUiEvent.FocusComposer)
    }

    fun cancelReply() {
        _uiState.update { it.copy(replyTo = null) }
    }

    fun startEditMessage(msg: ChatMessage) {
        val currentDraft = draftState.text.toString()
        setDraftText(msg.text)
        _uiState.update { state ->
            val prevEdit = state.editingState
            val isQueued = msg.isUser && !msg.optimistic && (msg.queued || msg.id in state.queuedIds)
            state.copy(
                replyTo = null,
                editingState = EditingMessageState(
                    messageId = msg.id,
                    previewText = ChatLogic.formatMessagePreview(msg),
                    previousDraft = prevEdit?.previousDraft ?: currentDraft,
                    previousAttachments = prevEdit?.previousAttachments ?: state.pendingAttachments,
                    previousJobAttachments = prevEdit?.previousJobAttachments ?: state.pendingJobAttachments,
                ),
                editingQueuedMessageId = if (isQueued) msg.id else null,
                pendingAttachments = msg.attachments.orEmpty(),
                pendingJobAttachments = msg.jobAttachments.orEmpty(),
            )
        }
        _events.tryEmit(ChatUiEvent.FocusComposer)
    }

    fun cancelEdit() {
        val edit = _uiState.value.editingState ?: return
        setDraftText(edit.previousDraft)
        _uiState.update { state ->
            state.copy(
                pendingAttachments = edit.previousAttachments,
                pendingJobAttachments = edit.previousJobAttachments,
                editingState = null,
                editingQueuedMessageId = null,
            )
        }
    }

    fun jumpToQuotedMessage(replyId: String) {
        if (_uiState.value.listItems.any { it.id == replyId }) {
            _events.tryEmit(ChatUiEvent.ScrollToMessage(replyId))
            return
        }
        if (_uiState.value.hasMore) {
            searchJumpJob?.cancel()
            searchJumpJob = viewModelScope.launch {
                if (loadHistoryUntil(replyId)) {
                    _events.tryEmit(ChatUiEvent.ScrollToMessage(replyId))
                }
            }
        }
    }

    // ---------------------------------------------------------------- In-Chat Full-Text Search

    fun openSearch() {
        _uiState.update { state ->
            if (state.searchActive) state else state.copy(searchActive = true)
        }
    }

    fun closeSearch() {
        searchJob?.cancel()
        searchJob = null
        searchJumpJob?.cancel()
        searchJumpJob = null
        lastServerSearchQuery = ""
        lastServerSearchMatches = emptyList()
        _uiState.update {
            it.copy(
                searchActive = false,
                searchQuery = "",
                searchHits = emptyList(),
                activeSearchHitIndex = -1,
                searchingServer = false,
                jumpingToSearchHit = false,
            )
        }
    }

    fun onSearchQueryChanged(rawQuery: String) {
        searchJob?.cancel()
        searchJumpJob?.cancel()
        val trimmed = rawQuery.trim()
        if (trimmed.isEmpty()) {
            lastServerSearchQuery = ""
            lastServerSearchMatches = emptyList()
            _uiState.update {
                it.copy(
                    searchQuery = rawQuery,
                    searchHits = emptyList(),
                    activeSearchHitIndex = -1,
                    searchingServer = false,
                    jumpingToSearchHit = false,
                )
            }
            return
        }

        val currentMessages = _uiState.value.messages
        val localHits = ChatLogic.findLocalSearchHits(currentMessages, trimmed)
        val initialIdx = if (localHits.isNotEmpty()) localHits.lastIndex else -1
        _uiState.update {
            it.copy(
                searchActive = true,
                searchQuery = rawQuery,
                searchHits = localHits,
                activeSearchHitIndex = initialIdx,
                searchingServer = it.hasMore,
                jumpingToSearchHit = false,
            )
        }
        if (initialIdx >= 0) {
            val targetId = localHits[initialIdx].messageId
            if (_uiState.value.listItems.any { it.id == targetId }) {
                _events.tryEmit(ChatUiEvent.ScrollToMessage(targetId))
            }
        }

        // Also query /pc/api/chat/search (debounced) so older unloaded history is searchable too.
        if (_uiState.value.hasMore || localHits.isEmpty()) {
            searchJob = viewModelScope.launch {
                delay(SEARCH_DEBOUNCE_MS)
                _uiState.update { it.copy(searchingServer = true) }
                try {
                    val res = repository.searchMessages(trimmed, limit = 100)
                    if (_uiState.value.searchQuery.trim() != trimmed) return@launch
                    lastServerSearchQuery = trimmed
                    val latestState = _uiState.value
                    lastServerSearchMatches = res.matches.filterNot { it.id in latestState.deletedIds }
                    val loadedIds = latestState.messages.mapTo(HashSet(latestState.messages.size)) { it.id }
                    val freshLocal = ChatLogic.findLocalSearchHits(latestState.messages, trimmed)
                    val merged = ChatLogic.mergeSearchHits(freshLocal, lastServerSearchMatches, loadedIds)
                    val prevActiveId = latestState.activeSearchMessageId
                    val preservedIdx = if (prevActiveId != null) {
                        merged.indexOfFirst { it.messageId == prevActiveId }
                    } else {
                        -1
                    }
                    val nextIdx = when {
                        merged.isEmpty() -> -1
                        preservedIdx >= 0 -> preservedIdx
                        else -> merged.lastIndex
                    }
                    _uiState.update {
                        it.copy(
                            searchHits = merged,
                            activeSearchHitIndex = nextIdx,
                            searchingServer = false,
                        )
                    }
                    if (nextIdx >= 0 && preservedIdx < 0) {
                        jumpToSearchHit(merged[nextIdx])
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Server might not support /search yet; gracefully keep local matches.
                    _uiState.update { it.copy(searchingServer = false) }
                }
            }
        }
    }

    fun navigateSearchMatch(delta: Int) {
        val state = _uiState.value
        val hits = state.searchHits
        if (hits.isEmpty()) return
        val nextIdx = ChatLogic.stepSearchIndex(state.activeSearchHitIndex, hits.size, delta)
        if (nextIdx !in hits.indices) return
        _uiState.update { it.copy(activeSearchHitIndex = nextIdx) }
        jumpToSearchHit(hits[nextIdx])
    }

    private fun jumpToSearchHit(hit: ChatSearchHit) {
        // Drop any slower jump still loading, or it would scroll away from this hit when it lands.
        searchJumpJob?.cancel()
        if (_uiState.value.listItems.any { it.id == hit.messageId }) {
            _uiState.update { it.copy(jumpingToSearchHit = false) }
            _events.tryEmit(ChatUiEvent.ScrollToMessage(hit.messageId))
            return
        }
        searchJumpJob = viewModelScope.launch {
            _uiState.update { it.copy(jumpingToSearchHit = true) }
            try {
                if (loadHistoryUntil(hit.messageId)) {
                    val cur = _uiState.value
                    val loadedIds = cur.messages.mapTo(HashSet(cur.messages.size)) { it.id }
                    val updatedHits = cur.searchHits.map { h ->
                        if (!h.loadedLocally && h.messageId in loadedIds) h.copy(loadedLocally = true) else h
                    }
                    _uiState.update { it.copy(searchHits = updatedHits, jumpingToSearchHit = false) }
                    _events.tryEmit(ChatUiEvent.ScrollToMessage(hit.messageId))
                } else {
                    _uiState.update { it.copy(jumpingToSearchHit = false) }
                    _events.tryEmit(ChatUiEvent.ShowToast("Message no longer in history"))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        jumpingToSearchHit = false,
                        error = e.message ?: "Failed to load matched message",
                    )
                }
            }
        }
    }

    private suspend fun loadHistoryUntil(targetId: String): Boolean = loadHistoryUntilMessage(
        targetId = targetId,
        current = { _uiState.value },
        fetch = { beforeId ->
            repository.fetchMessages(before = beforeId, limit = 200, includeId = targetId)
        },
        onLoaded = { res ->
            _uiState.update { cur -> ChatReducer.onOlderMessagesLoaded(cur, res.messages, res.hasMore, res.deletedIds, res.messageReactions) }
        },
    )

    // ---------------------------------------------------------------- New session & Stop/Interrupt

    fun startNewChat() {
        if (_uiState.value.resetting) return
        viewModelScope.launch {
            _uiState.update { it.copy(resetting = true, error = null) }
            try {
                val res = repository.startNewChat()
                val next = ChatReducer.onNewChatSuccess(_uiState.value, res)
                _uiState.value = next
                schedulePersistChatState(next.messages, next.engine, next.hasMore)
                isNearBottom = true
                _events.tryEmit(ChatUiEvent.ScrollToBottom(animated = true))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        resetting = false,
                        error = e.message ?: "Failed to start new conversation",
                    )
                }
            }
        }
    }

    fun stopGeneration() {
        if (!_uiState.value.running) return
        viewModelScope.launch {
            try {
                val stopped = repository.interruptActiveTurn()
                if (stopped) {
                    _events.tryEmit(ChatUiEvent.ShowToast("Stopped generation"))
                    refreshMessages(silent = true)
                } else {
                    _events.tryEmit(ChatUiEvent.ShowToast("Send a follow-up to queue or steer"))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(error = e.message ?: "Could not stop generation") }
            }
        }
    }

    // ---------------------------------------------------------------- Model & Effort picker

    private fun isAgentSettingsCacheIncomplete(settings: ChatAgentSettings?): Boolean =
        settings == null ||
            settings.claude.models.isEmpty() ||
            settings.gemini.models.isEmpty() ||
            settings.kiro.models.isEmpty() ||
            settings.codex.models.isEmpty()

    fun refreshAgentSettingsOnPickerOpen() {
        val cur = _uiState.value.agentSettings
        val incomplete = isAgentSettingsCacheIncomplete(cur)
        refreshAgentSettings(
            force = incomplete,
            maxAgeMs = if (incomplete) 0L else MODEL_PICKER_REFRESH_TTL_MS,
        )
    }

    fun refreshAgentSettings(
        force: Boolean = true,
        maxAgeMs: Long = AGENT_SETTINGS_TTL_MS,
    ) {
        if (isMember) return
        val cur = _uiState.value.agentSettings
        val incomplete = isAgentSettingsCacheIncomplete(cur)
        val now = System.currentTimeMillis()
        if (!force &&
            !incomplete &&
            (now - lastAgentSettingsFetchMs) < maxAgeMs
        ) {
            return
        }
        if (pendingModelApplies > 0 || _uiState.value.applyingModel || agentSettingsJob?.isActive == true) {
            return
        }
        agentSettingsJob = viewModelScope.launch {
            _uiState.update { it.copy(settingsLoading = true, settingsError = null) }
            try {
                val settings = repository.getAgentSettings()
                if (pendingModelApplies == 0) {
                    lastAgentSettingsFetchMs = System.currentTimeMillis()
                    _uiState.update { it.copy(agentSettings = settings, settingsLoading = false, settingsError = null) }
                } else {
                    _uiState.update { it.copy(settingsLoading = false) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        settingsLoading = false,
                        settingsError = e.message ?: "Failed to load agent settings",
                    )
                }
            }
        }
    }

    fun clearApplyModelError() {
        _uiState.update { it.copy(applyModelError = null) }
    }

    fun applyModelSelection(selection: AgentSelectionResult) {
        val prevEngine = _uiState.value.engine
        val prevSettings = _uiState.value.agentSettings
        val engineChanged = selection.engine != prevEngine

        _uiState.update { state ->
            val optimisticSettings = state.agentSettings?.let { cur ->
                cur.copy(
                    claude = selection.patch.claude?.let { p ->
                        cur.claude.copy(
                            model = p.model ?: cur.claude.model,
                            effort = p.effort ?: cur.claude.effort,
                        )
                    } ?: cur.claude,
                    gemini = selection.patch.gemini?.let { p ->
                        cur.gemini.copy(
                            instanceId = p.instanceId ?: cur.gemini.instanceId,
                            model = p.model ?: cur.gemini.model,
                            thoughtLevel = p.thoughtLevel ?: cur.gemini.thoughtLevel,
                        )
                    } ?: cur.gemini,
                    kiro = selection.patch.kiro?.let { p ->
                        cur.kiro.copy(
                            instanceId = p.instanceId ?: cur.kiro.instanceId,
                            model = p.model ?: cur.kiro.model,
                            reasoningEffort = p.reasoningEffort ?: cur.kiro.reasoningEffort,
                            mode = p.mode ?: cur.kiro.mode,
                        )
                    } ?: cur.kiro,
                    codex = selection.patch.codex?.let { p ->
                        val nextTier = p.serviceTier ?: p.fastMode?.let { if (it) "priority" else "default" } ?: cur.codex.serviceTier
                        val nextFast = p.fastMode ?: p.serviceTier?.let { it.equals("priority", ignoreCase = true) || it.equals("fast", ignoreCase = true) } ?: cur.codex.fastMode
                        cur.codex.copy(
                            instanceId = p.instanceId ?: cur.codex.instanceId,
                            model = p.model ?: cur.codex.model,
                            reasoningEffort = p.reasoningEffort ?: cur.codex.reasoningEffort,
                            fastMode = nextFast,
                            serviceTier = nextTier,
                        )
                    } ?: cur.codex,
                )
            }
            state.copy(
                engine = selection.engine,
                agentSettings = optimisticSettings,
                applyingModel = true,
                applyModelError = null,
            )
        }

        pendingModelApplies += 1
        viewModelScope.launch {
            try {
                modelApplyMutex.withLock {
                    if (!selection.patch.isEmpty) {
                        val updated = repository.updateAgentSettings(selection.patch)
                        lastAgentSettingsFetchMs = System.currentTimeMillis()
                        if (pendingModelApplies <= 1) {
                            _uiState.update { it.copy(agentSettings = updated) }
                        }
                    }
                    if (engineChanged) {
                        repository.switchAgent(selection.engine)
                        val cur = _uiState.value
                        schedulePersistChatState(cur.messages, cur.engine, cur.hasMore)
                    }
                }
                _uiState.update { it.copy(applyModelError = null) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (pendingModelApplies <= 1) {
                    _uiState.update {
                        it.copy(
                            engine = prevEngine,
                            agentSettings = prevSettings,
                            applyModelError = e.message ?: "Failed to update model settings",
                        )
                    }
                } else {
                    _uiState.update {
                        it.copy(applyModelError = e.message ?: "Failed to update model settings")
                    }
                }
            } finally {
                pendingModelApplies = (pendingModelApplies - 1).coerceAtLeast(0)
                if (pendingModelApplies == 0) {
                    _uiState.update { it.copy(applyingModel = false) }
                }
            }
        }
    }

    // ---------------------------------------------------------------- OG Link Previews

    fun requestLinkPreview(url: String) {
        val key = url.trim()
        if (key.isEmpty()) return
        if (_uiState.value.linkPreviews.containsKey(key)) return

        val (hit, cached) = repository.getCachedLinkPreview(key)
        if (hit) {
            _uiState.update { state ->
                if (state.linkPreviews.containsKey(key) && state.linkPreviews[key] == cached) {
                    state
                } else {
                    state.copy(linkPreviews = state.linkPreviews + (key to cached))
                }
            }
            return
        }

        viewModelScope.launch {
            val preview = repository.fetchLinkPreview(key)
            _uiState.update { state ->
                if (state.linkPreviews.containsKey(key) && state.linkPreviews[key] == preview) {
                    state
                } else {
                    state.copy(linkPreviews = state.linkPreviews + (key to preview))
                }
            }
        }
    }

    // ---------------------------------------------------------------- Live T3 Thread Status & Peek

    fun markRecentThreadsSeen() {
        val state = _uiState.value
        val newest = state.threads.mapNotNull { it.settledAt }.maxOrNull() ?: return
        if (newest <= state.lastSeenRecentTs) return
        _uiState.update { it.copy(lastSeenRecentTs = newest) }
        repository.saveSeenRecent(newest)
    }

    fun focusThreadInput(thread: ChatBackgroundThread): Boolean {
        val request = _uiState.value.pendingRequests.firstOrNull {
            it.threadId == thread.threadId && (thread.needsInputId == null ||
                it.key.equals(thread.needsInputId, ignoreCase = true) || it.requestId == thread.needsInputId)
        } ?: return false
        _uiState.update { ChatReducer.reopenPendingRequest(it, request.key).copy(focusedRequestKey = request.key) }
        return true
    }

    private fun updateThreads(action: suspend () -> ChatSseEvent.Threads) {
        if (isMember) return
        val serverId = _uiState.value.sseServerId
        viewModelScope.launch {
            try {
                val response = action()
                _uiState.update {
                    if (it.sseServerId == serverId) ChatReducer.onSseEvent(it, response) else it
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _events.tryEmit(ChatUiEvent.ShowToast(e.message ?: "Could not update background threads"))
            }
        }
    }

    fun refreshBackgroundThreads() = updateThreads { repository.fetchBackgroundThreads() }

    fun clearRecentThreads() = updateThreads { repository.clearRecentThreads() }

    fun stopBackgroundThread(threadId: String) = updateThreads {
        repository.stopBackgroundThread(threadId)
        repository.fetchBackgroundThreads()
    }

    fun unwatchBackgroundThread(threadId: String) = updateThreads {
        repository.unwatchBackgroundThread(threadId)
        repository.fetchBackgroundThreads()
    }

    fun requestT3ThreadPeek(threadId: String, force: Boolean = false) {
        val key = threadId.trim()
        if (key.isEmpty() || isMember) return
        if (!force) {
            val (hit, cached) = repository.getCachedT3ThreadPeek(key)
            if (hit) {
                _uiState.update { state ->
                    if (state.t3ThreadPeeks.containsKey(key) && state.t3ThreadPeeks[key] == cached) {
                        state
                    } else {
                        state.copy(t3ThreadPeeks = state.t3ThreadPeeks + (key to cached))
                    }
                }
                return
            }
            if (key in _uiState.value.t3ThreadPeekLoading) return
        }

        _uiState.update { it.copy(t3ThreadPeekLoading = it.t3ThreadPeekLoading + key) }
        viewModelScope.launch {
            try {
                val peek = repository.fetchT3ThreadPeek(key, forceRefresh = force)
                _uiState.update { state ->
                    state.copy(
                        t3ThreadPeeks = if (peek != null || !state.t3ThreadPeeks.containsKey(key)) {
                            state.t3ThreadPeeks + (key to peek)
                        } else {
                            state.t3ThreadPeeks
                        },
                        t3ThreadPeekLoading = state.t3ThreadPeekLoading - key,
                    )
                }
            } catch (e: CancellationException) {
                _uiState.update { it.copy(t3ThreadPeekLoading = it.t3ThreadPeekLoading - key) }
                throw e
            } catch (_: Exception) {
                _uiState.update { it.copy(t3ThreadPeekLoading = it.t3ThreadPeekLoading - key) }
            }
        }
    }

    // ---------------------------------------------------------------- Wave 2: Pending requests, Secrets, T3 Queue, Stash, Annotation, Quota

    private fun updatePendingQueuePollingLoop() {
        val s = _uiState.value
        // While Chat SSE is connected, the server pushes both `pending_inputs` and `queue`
        // directly from T3 SEP-3415 event streams — only poll as a disconnected fallback.
        val shouldPoll = isForeground && !s.sseConnected && (
            s.running ||
                s.pendingRequests.isNotEmpty() ||
                s.t3QueuedRuns.isNotEmpty() ||
                s.queuedIds.isNotEmpty()
            )
        if (!shouldPoll) {
            pendingQueuePollJob?.cancel()
            pendingQueuePollJob = null
            return
        }
        if (pendingQueuePollJob?.isActive == true) return
        pendingQueuePollJob = viewModelScope.launch {
            while (isActive && isForeground) {
                delay(PENDING_QUEUE_POLL_MS)
                val cur = _uiState.value
                val keepGoing = !cur.sseConnected && (
                    cur.running ||
                        cur.pendingRequests.isNotEmpty() ||
                        cur.t3QueuedRuns.isNotEmpty() ||
                        cur.queuedIds.isNotEmpty()
                    )
                if (!keepGoing) break
                refreshPendingRequestsAndQueue()
            }
        }
    }

    fun refreshPendingRequestsAndQueue() {
        viewModelScope.launch {
            coroutineScope {
                val pendingDef = async { runCatching { repository.fetchPendingInputs() }.getOrNull() }
                val queueDef = async { runCatching { repository.fetchQueue() }.getOrNull() }
                val pending = pendingDef.await()
                val queue = queueDef.await()
                _uiState.update { cur ->
                    val withPending = if (pending != null) {
                        ChatReducer.onPendingInputs(cur, pending.inputs, pending.backgroundTasks)
                    } else {
                        cur
                    }
                    val nextQueue = queue ?: withPending.t3QueuedRuns
                    if (nextQueue == withPending.t3QueuedRuns) withPending else withPending.copy(t3QueuedRuns = nextQueue)
                }
                updatePendingQueuePollingLoop()
            }
        }
    }

    fun respondToPendingRequest(request: PendingUserRequest, answers: JsonObject) {
        val key = request.key
        if (request.requestId.isBlank() || key in _uiState.value.submittingRequestIds) return
        if (answers.isEmpty()) return
        _uiState.update { it.copy(submittingRequestIds = it.submittingRequestIds + key) }
        viewModelScope.launch {
            try {
                val body = buildJsonObject {
                    put("kind", "question")
                    put("threadId", request.threadId.orEmpty())
                    put("requestId", request.requestId)
                    put("answers", answers)
                }
                val remaining = repository.answerPendingInput(body)
                _uiState.update { state ->
                    ChatReducer.onPendingInputs(
                        state.copy(submittingRequestIds = state.submittingRequestIds - key),
                        remaining,
                        state.backgroundTasks,
                    )
                }
                _events.tryEmit(ChatUiEvent.ShowToast("Answer sent"))
                refreshMessages(silent = true, preferDelta = true)
            } catch (e: CancellationException) {
                _uiState.update { it.copy(submittingRequestIds = it.submittingRequestIds - key) }
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        submittingRequestIds = it.submittingRequestIds - key,
                        error = e.message ?: "Failed to send answer",
                    )
                }
                refreshPendingRequestsAndQueue()
            }
        }
    }

    /**
     * Save (`fieldValues != null`) or decline a T3 secret request. Values only go into the one
     * HTTPS request body: never into chat messages, drafts, the local cache, or logs.
     */
    fun submitSecretRequest(request: PendingUserRequest, fieldValues: Map<String, String>?) {
        val key = request.key
        if (request.requestId.isBlank() || key in _uiState.value.submittingRequestIds) return
        if (fieldValues != null && !PendingInputParser.canSave(request.secretFields, fieldValues)) return
        _uiState.update { it.copy(submittingRequestIds = it.submittingRequestIds + key) }
        viewModelScope.launch {
            try {
                val remaining = repository.answerPendingInput(PendingInputParser.secretAnswerBody(request, fieldValues))
                _uiState.update { state ->
                    ChatReducer.onPendingInputs(
                        state.copy(submittingRequestIds = state.submittingRequestIds - key),
                        remaining,
                        state.backgroundTasks,
                    )
                }
                _events.tryEmit(ChatUiEvent.ShowToast(if (fieldValues == null) "Declined" else "Saved securely"))
            } catch (e: CancellationException) {
                _uiState.update { it.copy(submittingRequestIds = it.submittingRequestIds - key) }
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        submittingRequestIds = it.submittingRequestIds - key,
                        error = e.message ?: "Failed to send secret",
                    )
                }
                refreshPendingRequestsAndQueue()
            }
        }
    }

    fun dismissPendingRequest(requestKey: String) {
        _uiState.update { state -> ChatReducer.dismissPendingRequest(state, requestKey) }
    }

    fun reopenPendingRequest(requestKey: String) {
        _uiState.update { state -> ChatReducer.reopenPendingRequest(state, requestKey) }
    }

    fun editQueuedRun(item: QueuedRunItem, updatedText: String?) {
        if (item.source == QueuedRunSource.LOCAL_CHAT_QUEUE) {
            item.localMessage?.let { startEditMessage(it) }
            return
        }
        val clean = updatedText?.trim().orEmpty()
        if (clean.isEmpty() || item.id in _uiState.value.queueBusyIds) return
        _uiState.update { it.copy(queueBusyIds = it.queueBusyIds + item.id) }
        viewModelScope.launch {
            try {
                repository.performQueueAction(action = "edit", queuedRunId = item.id, text = clean)
                _uiState.update { state ->
                    state.copy(
                        t3QueuedRuns = state.t3QueuedRuns.map { q ->
                            if (q.id == item.id) q.copy(text = clean) else q
                        },
                        queueBusyIds = state.queueBusyIds - item.id,
                    )
                }
                _events.tryEmit(ChatUiEvent.ShowToast("Updated queued message"))
                refreshPendingRequestsAndQueue()
            } catch (e: CancellationException) {
                _uiState.update { it.copy(queueBusyIds = it.queueBusyIds - item.id) }
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        queueBusyIds = it.queueBusyIds - item.id,
                        error = e.message ?: "Could not edit queued message",
                    )
                }
            }
        }
    }

    fun cancelQueuedRun(item: QueuedRunItem) {
        if (item.source == QueuedRunSource.LOCAL_CHAT_QUEUE) {
            item.localMessage?.let { deleteQueuedMessage(it) }
            return
        }
        if (item.id in _uiState.value.queueBusyIds) return
        _uiState.update { it.copy(queueBusyIds = it.queueBusyIds + item.id) }
        viewModelScope.launch {
            try {
                repository.performQueueAction(action = "cancel", queuedRunId = item.id)
                _uiState.update { state ->
                    state.copy(
                        t3QueuedRuns = state.t3QueuedRuns.filterNot { it.id == item.id },
                        queueBusyIds = state.queueBusyIds - item.id,
                    )
                }
                _events.tryEmit(ChatUiEvent.ShowToast("Cancelled queued message"))
                refreshMessages(silent = true, preferDelta = true)
            } catch (e: CancellationException) {
                _uiState.update { it.copy(queueBusyIds = it.queueBusyIds - item.id) }
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        queueBusyIds = it.queueBusyIds - item.id,
                        error = e.message ?: "Could not cancel queued message",
                    )
                }
            }
        }
    }

    fun steerQueuedRun(item: QueuedRunItem) {
        if (item.source == QueuedRunSource.LOCAL_CHAT_QUEUE) {
            item.localMessage?.let { steerQueuedMessage(it) }
            return
        }
        if (item.id in _uiState.value.queueBusyIds) return
        _uiState.update { it.copy(queueBusyIds = it.queueBusyIds + item.id) }
        viewModelScope.launch {
            try {
                val res = repository.performQueueAction(action = "promote_to_steer", queuedRunId = item.id)
                val next = ChatReducer.onQueueSteerSuccess(
                    state = _uiState.value,
                    queuedRunId = item.id,
                    itemText = item.text,
                    responseUserMessage = res.userMessage,
                    serverRunning = res.running,
                    optimisticSteeredIds = snapshotSteeredIds(),
                )
                _uiState.value = next
                schedulePersistChatState(next.messages, next.engine, next.hasMore)
                _events.tryEmit(ChatUiEvent.ShowToast("Steering active turn"))
                updatePollingLoop()
                updatePendingQueuePollingLoop()
                refreshMessages(silent = true, preferDelta = true)
                refreshPendingRequestsAndQueue()
            } catch (e: CancellationException) {
                _uiState.update { it.copy(queueBusyIds = it.queueBusyIds - item.id) }
                throw e
            } catch (e: Exception) {
                val errMsg = e.message ?: "Could not steer queued message"
                _uiState.update {
                    it.copy(
                        queueBusyIds = it.queueBusyIds - item.id,
                        error = errMsg,
                    )
                }
                _events.tryEmit(ChatUiEvent.ShowToast(errMsg))
                refreshPendingRequestsAndQueue()
            }
        }
    }

    fun approveProposedPlan() {
        if (_uiState.value.uploadingCount > 0) return
        sendMessagePayload(
            text = "Proceed with the plan.",
            attachments = emptyList(),
            clearComposer = false,
            replyTo = null,
            restoreEditOnError = null,
        )
    }

    fun givePlanFeedback(msg: ChatMessage) {
        startReply(msg)
    }

    fun stashCurrentDraft() {
        val current = draftState.text.toString().trim()
        if (current.isEmpty()) return
        val entry = StashedDraft(
            id = "stash-${System.currentTimeMillis()}-${current.hashCode()}",
            text = current,
            createdAtMs = System.currentTimeMillis(),
        )
        val next = (listOf(entry) + _uiState.value.stashedDrafts.filterNot { it.text == current })
            .take(MAX_STASHED_DRAFTS)
        draftState.clearText()
        _uiState.update { it.copy(stashedDrafts = next) }
        persistStashedDrafts(next)
        _events.tryEmit(ChatUiEvent.ShowToast("Draft stashed"))
    }

    fun restoreStashedDraft(entry: StashedDraft) {
        val existing = draftState.text.toString().trim()
        val remaining = _uiState.value.stashedDrafts.filterNot { it.id == entry.id }
        val next = if (existing.isNotEmpty() && existing != entry.text) {
            val swapped = StashedDraft(
                id = "stash-${System.currentTimeMillis()}-${existing.hashCode()}",
                text = existing,
                createdAtMs = System.currentTimeMillis(),
            )
            (listOf(swapped) + remaining).take(MAX_STASHED_DRAFTS)
        } else {
            remaining
        }
        setDraftText(entry.text)
        _uiState.update { it.copy(stashedDrafts = next) }
        persistStashedDrafts(next)
        _events.tryEmit(ChatUiEvent.FocusComposer)
    }

    fun deleteStashedDraft(id: String) {
        val next = _uiState.value.stashedDrafts.filterNot { it.id == id }
        _uiState.update { it.copy(stashedDrafts = next) }
        persistStashedDrafts(next)
    }

    private fun persistStashedDrafts(drafts: List<StashedDraft>) {
        val prefs = appPrefs ?: return
        viewModelScope.launch {
            val encoded = if (drafts.isEmpty()) "" else stashJson.encodeToString(drafts)
            runCatching { prefs.setChatStashedDraftsJson(encoded) }
        }
    }

    suspend fun downloadAttachmentBytes(url: String): ByteArray {
        val src = repository.resolveAttachmentSource(url)
        return repository.downloadAttachmentBytes(src)
    }

    suspend fun downloadAttachmentToFile(
        url: String,
        dest: java.io.File,
        expectedBytes: Long = 0L,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ) {
        repository.downloadAttachmentToFile(
            pathOrUrl = url,
            dest = dest,
            expectedBytes = expectedBytes,
            onProgress = onProgress,
        )
    }

    fun replacePendingAttachment(oldAttachmentId: String, annotatedFile: PickedLocalFile) {
        _uiState.update { it.copy(uploadingCount = it.uploadingCount + 1, error = null) }
        viewModelScope.launch {
            try {
                val uploaded = repository.uploadAttachment(annotatedFile)
                _uiState.update { state ->
                    val replaced = state.pendingAttachments.map { att ->
                        if (att.id == oldAttachmentId) uploaded else att
                    }
                    val finalList = if (replaced.any { it.id == uploaded.id }) replaced else replaced + uploaded
                    state.copy(
                        pendingAttachments = finalList.take(MAX_ATTACHMENTS),
                        uploadingCount = (state.uploadingCount - 1).coerceAtLeast(0),
                    )
                }
                _events.tryEmit(ChatUiEvent.ShowToast("Annotation saved"))
            } catch (e: CancellationException) {
                _uiState.update { it.copy(uploadingCount = (it.uploadingCount - 1).coerceAtLeast(0)) }
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        uploadingCount = (it.uploadingCount - 1).coerceAtLeast(0),
                        error = e.message ?: "Failed to save annotated image",
                    )
                }
            }
        }
    }

    fun refreshAgentUsage(force: Boolean = false) {
        if (isMember) return
        val now = System.currentTimeMillis()
        if (!force &&
            _uiState.value.agentUsage != null &&
            (now - lastAgentUsageFetchMs) < AGENT_USAGE_TTL_MS
        ) {
            return
        }
        viewModelScope.launch {
            try {
                val usage = repository.fetchAgentUsage(force = force)
                lastAgentUsageFetchMs = System.currentTimeMillis()
                _uiState.update { it.copy(agentUsage = usage) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Gracefully keep cached quota without interrupting chat
            }
        }
    }

    fun dismissQuotaBanner() {
        _uiState.update { it.copy(dismissedQuotaBannerKey = it.activeQuotaBannerKey) }
    }

    fun applySuggestedInstanceSwitch(target: SuggestedInstanceSwitch) {
        val patch = when {
            target.targetEngine == ChatEngines.GEMINI && !target.targetInstanceId.isNullOrBlank() -> {
                ChatAgentSettingsPatch(
                    gemini = GeminiSettingsPatch(instanceId = target.targetInstanceId),
                )
            }
            target.targetEngine == ChatEngines.KIRO && !target.targetInstanceId.isNullOrBlank() -> {
                ChatAgentSettingsPatch(
                    kiro = KiroSettingsPatch(instanceId = target.targetInstanceId),
                )
            }
            target.targetEngine == ChatEngines.CODEX && !target.targetInstanceId.isNullOrBlank() -> {
                ChatAgentSettingsPatch(
                    codex = CodexSettingsPatch(instanceId = target.targetInstanceId),
                )
            }
            else -> ChatAgentSettingsPatch()
        }
        applyModelSelection(
            AgentSelectionResult(
                engine = target.targetEngine,
                patch = patch,
            ),
        )
        _uiState.update { it.copy(dismissedQuotaBannerKey = null) }
        _events.tryEmit(ChatUiEvent.ShowToast("Switched to ${target.targetLabel}"))
    }

    fun quickSwitchEngine(targetEngine: String) {
        val norm = ChatEngines.normalize(targetEngine)
        draftState.clearText()
        if (_uiState.value.engine == norm) {
            _events.tryEmit(ChatUiEvent.ShowToast("Already using ${ChatLogic.formatEngineLabel(norm)}"))
            return
        }
        applyModelSelection(
            AgentSelectionResult(
                engine = norm,
                patch = ChatAgentSettingsPatch(),
            ),
        )
        _events.tryEmit(ChatUiEvent.ShowToast("Switched to ${ChatLogic.formatEngineLabel(norm)}"))
    }

    fun sendSlashCommandLiteral(commandText: String) {
        val clean = commandText.trim()
        if (clean.isEmpty()) return
        draftState.clearText()
        sendMessagePayload(
            text = clean,
            attachments = emptyList(),
            clearComposer = true,
            replyTo = null,
            restoreEditOnError = null,
        )
    }

    fun notifyCopied(label: String = "Copied") {
        _events.tryEmit(ChatUiEvent.ShowToast(label))
    }

    // ---------------------------------------------------------------- Remote Browser Handoff

    fun refreshBrowserHandoffs() {
        val repo = browserHandoffRepository ?: return
        viewModelScope.launch {
            val before = _uiState.value
            val active = runCatching { repo.getActiveHandoffs() }.getOrNull() ?: return@launch
            _uiState.update { state ->
                if (state.handoffEventId != before.handoffEventId || state.browserHandoffs != before.browserHandoffs) {
                    state
                } else {
                    ChatReducer.onBrowserHandoffsLoaded(state, active)
                }
            }
            pruneStaleHandoffPreviews(_uiState.value.browserHandoffs)
        }
    }

    fun openBrowserHandoff(handoffId: String) {
        val cleanId = handoffId.trim()
        if (cleanId.isEmpty()) return
        val existing = _uiState.value.browserHandoffs.firstOrNull { it.id == cleanId && it.isActive }
        if (existing != null) {
            _uiState.update { it.copy(activeBrowserHandoffId = cleanId) }
            return
        }
        val repo = browserHandoffRepository ?: return
        viewModelScope.launch {
            val before = _uiState.value.handoffEventId
            val direct = runCatching { repo.getHandoff(cleanId) }.getOrNull()?.takeIf { it.isActive && it.id == cleanId }
            _uiState.update { state ->
                when {
                    state.browserHandoffs.any { it.id == cleanId } -> state.copy(activeBrowserHandoffId = cleanId)
                    direct != null && state.handoffEventId == before -> state.copy(
                        browserHandoffs = state.browserHandoffs + direct,
                        activeBrowserHandoffId = cleanId,
                    )
                    else -> state
                }
            }
            if (_uiState.value.activeBrowserHandoffId != cleanId) {
                _events.tryEmit(ChatUiEvent.ShowToast("Browser handoff unavailable"))
            }
        }
    }

    fun minimizeBrowserHandoff() {
        _uiState.update { it.copy(activeBrowserHandoffId = null) }
    }

    fun streamBrowserHandoff(handoffId: String): Flow<HandoffStreamEvent>? =
        browserHandoffRepository?.streamHandoff(handoffId)

    fun sendBrowserHandoffInput(handoffId: String, events: List<BrowserHandoffInputEvent>) {
        if (handoffId.isBlank() || events.isEmpty() || browserHandoffRepository == null) return
        handoffInputQueue.trySend(handoffId to events)
    }

    fun updateHandoffPreview(handoffId: String, bitmap: ImageBitmap) {
        if (handoffId.isBlank()) return
        _handoffPreviews.update { it + (handoffId to bitmap) }
    }

    fun ensureHandoffPreviewFrame(handoffId: String) {
        val cleanId = handoffId.trim()
        val repo = browserHandoffRepository ?: return
        if (cleanId.isEmpty() || _handoffPreviews.value.containsKey(cleanId)) return
        if (handoffPreviewTargetId == cleanId && handoffPreviewJob?.isActive == true) return
        handoffPreviewJob?.cancel()
        handoffPreviewTargetId = cleanId
        handoffPreviewJob = viewModelScope.launch {
            try {
                val frame = withTimeoutOrNull(6_000L) {
                    repo.streamHandoff(cleanId).firstOrNull { it is HandoffStreamEvent.Frame } as? HandoffStreamEvent.Frame
                }
                if (frame != null) {
                    _handoffPreviews.update { it + (cleanId to frame.bitmap) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    fun completeBrowserHandoff(handoffId: String, status: String) {
        val cleanId = handoffId.trim()
        val repo = browserHandoffRepository ?: return
        if (cleanId.isEmpty() || cleanId in _uiState.value.handoffActionBusyIds) return
        _uiState.update { it.copy(handoffActionBusyIds = it.handoffActionBusyIds + cleanId) }
        viewModelScope.launch {
            try {
                val ok = repo.completeHandoff(cleanId, status)
                _uiState.update { state ->
                    val remaining = state.browserHandoffs.filterNot { it.id == cleanId }
                    state.copy(
                        browserHandoffs = if (ok) remaining else state.browserHandoffs,
                        activeBrowserHandoffId = if (ok && state.activeBrowserHandoffId == cleanId) null else state.activeBrowserHandoffId,
                        handoffActionBusyIds = state.handoffActionBusyIds - cleanId,
                    )
                }
                if (ok) {
                    _handoffPreviews.update { it - cleanId }
                    _events.tryEmit(
                        ChatUiEvent.ShowToast(
                            if (status == "done") "Browser handoff complete" else "Browser handoff cancelled",
                        ),
                    )
                } else {
                    _events.tryEmit(ChatUiEvent.ShowToast("Could not update browser handoff"))
                    refreshBrowserHandoffs()
                }
            } catch (e: CancellationException) {
                _uiState.update { it.copy(handoffActionBusyIds = it.handoffActionBusyIds - cleanId) }
                throw e
            } catch (_: Exception) {
                _uiState.update { it.copy(handoffActionBusyIds = it.handoffActionBusyIds - cleanId) }
                refreshBrowserHandoffs()
            }
        }
    }

    private fun pruneStaleHandoffPreviews(active: List<BrowserHandoffSession>) {
        val activeIds = active.mapTo(HashSet()) { it.id }
        _handoffPreviews.update { map ->
            if (map.keys.all { it in activeIds }) map else map.filterKeys { it in activeIds }
        }
    }

    override fun onCleared() {
        handoffPreviewJob?.cancel()
        handoffInputQueue.close()
        pauseGraceJob?.cancel()
        sseJob?.cancel()
        refreshMessagesJob?.cancel()
        pollJob?.cancel()
        pendingQueuePollJob?.cancel()
        persistJob?.cancel()
        deltaFlushJob?.cancel()
        searchJob?.cancel()
        searchJumpJob?.cancel()
        agentSettingsJob?.cancel()
        super.onCleared()
    }

    companion object {
        private const val DISCONNECTED_POLL_MS = 1_500L
        private const val DISCONNECTED_POLL_MAX_MS = 6_000L
        private const val PENDING_QUEUE_POLL_MS = 3_500L
        private const val PAUSE_SSE_GRACE_MS = 30_000L
        private const val AGENT_SETTINGS_TTL_MS = 5L * 60L * 1000L
        private const val MODEL_PICKER_REFRESH_TTL_MS = 15_000L
        private const val AGENT_USAGE_TTL_MS = 90_000L
        private const val CACHE_PERSIST_DEBOUNCE_MS = 500L
        private const val DELTA_UI_BATCH_MS = 40L
        private const val PREWARM_THROTTLE_MS = 45_000L
        private const val SEARCH_DEBOUNCE_MS = 220L
        private const val MAX_STASHED_DRAFTS = 8

        fun factory(
            repository: ChatRepository,
            appPrefs: AppPrefs? = null,
            browserHandoffRepository: BrowserHandoffRepository? = null,
            isMember: Boolean = false,
        ): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    require(modelClass.isAssignableFrom(ChatViewModel::class.java)) {
                        "Unknown ViewModel class: ${modelClass.name}"
                    }
                    return ChatViewModel(repository, appPrefs, browserHandoffRepository, isMember) as T
                }
            }
    }
}
