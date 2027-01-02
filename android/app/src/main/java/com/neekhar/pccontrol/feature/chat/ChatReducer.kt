package com.neekhar.pccontrol.feature.chat

import androidx.compose.runtime.Immutable
import com.neekhar.pccontrol.core.storage.ChatBusySendMode
import com.neekhar.pccontrol.feature.agent.AgentUsageResponse
import kotlinx.serialization.json.JsonPrimitive

@Immutable
data class ChatUiState(
    val messages: List<ChatMessage> = emptyList(),
    val queuedIds: Set<String> = emptySet(),
    val engine: String = ChatEngines.CLAUDE,
    val hasMore: Boolean = false,
    val running: Boolean = false,
    val busyKind: String? = null,
    val busyReason: String? = null,
    val captainStatus: String? = null,
    val busySince: Double? = null,
    val backgroundTasks: List<ChatBackgroundTask> = emptyList(),
    val threads: List<ChatBackgroundThread> = emptyList(),
    val threadsRev: Long = 0,
    val threadsUpdatedAt: Long = 0,
    val lastSeenRecentTs: Double = 0.0,
    val focusedRequestKey: String? = null,
    val activeProgress: ChatProgress? = null,
    val sseConnected: Boolean = false,
    val loadingInitial: Boolean = true,
    val loadingOlder: Boolean = false,
    val sending: Boolean = false,
    val sendingCount: Int = 0,
    val resetting: Boolean = false,
    val draft: String = "",
    val pendingAttachments: List<ChatAttachment> = emptyList(),
    val pendingJobAttachments: List<ChatJobAttachment> = emptyList(),
    val pendingFocusComposer: Boolean = false,
    val uploadingCount: Int = 0,
    val replyTo: ChatReplyRef? = null,
    val editingState: EditingMessageState? = null,
    val editingQueuedMessageId: String? = null,
    val error: String? = null,
    val agentSettings: ChatAgentSettings? = null,
    val settingsLoading: Boolean = false,
    val settingsError: String? = null,
    val applyingModel: Boolean = false,
    val applyModelError: String? = null,
    val unreadCount: Int = 0,
    val linkPreviews: Map<String, LinkPreview?> = emptyMap(),
    val t3ThreadPeeks: Map<String, T3ThreadPeekResponse?> = emptyMap(),
    val t3ThreadPeekLoading: Set<String> = emptySet(),
    val quotedCitations: List<QuotedCitation> = emptyList(),
    val newDividerAfterMessageId: String? = null,
    val searchActive: Boolean = false,
    val searchQuery: String = "",
    val searchHits: List<ChatSearchHit> = emptyList(),
    val activeSearchHitIndex: Int = -1,
    val searchingServer: Boolean = false,
    val jumpingToSearchHit: Boolean = false,
    // Wave 2 state
    val pendingRequests: List<PendingUserRequest> = emptyList(),
    val submittingRequestIds: Set<String> = emptySet(),
    val dismissedRequestIds: Set<String> = emptySet(),
    val t3QueuedRuns: List<QueuedRunItem> = emptyList(),
    val queueBusyIds: Set<String> = emptySet(),
    val stashedDrafts: List<StashedDraft> = emptyList(),
    val agentUsage: AgentUsageResponse? = null,
    val dismissedQuotaBannerKey: String? = null,
    val redactedSecretClientIds: Set<String> = emptySet(),
    val busySendMode: ChatBusySendMode = ChatBusySendMode.QUEUE,
    // Remote Browser Handoff state
    val browserHandoffs: List<BrowserHandoffSession> = emptyList(),
    val handoffEventId: Long? = null,
    val activeBrowserHandoffId: String? = null,
    val handoffActionBusyIds: Set<String> = emptySet(),
    val lastSseEventId: Long? = null,
    val sseServerId: String? = null,
    val deletedIds: Set<String> = emptySet(),
    /** Reactions tapped locally and not yet confirmed; shown over any server copy until they settle. */
    val pendingReactions: Map<String, List<String>> = emptyMap(),
) {
    val activeSearchMessageId: String?
        get() = searchHits.getOrNull(activeSearchHitIndex)?.messageId

    val activityPhase: ChatActivityPhase
        get() = ChatLogic.activityPhase(running = running, sending = sending, busyKind = busyKind)

    val listItems: List<ChatMessage> by lazy(LazyThreadSafetyMode.NONE) {
        val rawItems = ChatLogic.buildChatListItems(
            messages = messages,
            running = running,
            sending = sending,
            engine = engine,
            activeProgress = activeProgress,
            queuedIds = queuedIds,
            waitingOnBackground = activityPhase == ChatActivityPhase.BACKGROUND,
        )
        // Suppress queued user messages from the timeline while they are already shown in
        // QueuedRunsBar above the composer so follow-ups never appear twice on screen.
        val deduped = if (running && displayQueuedRuns.isNotEmpty()) {
            val queuedRunIds = displayQueuedRuns.mapTo(HashSet()) { it.id }
            val queuedRunTexts = displayQueuedRuns.mapNotNullTo(HashSet()) { q ->
                q.text.trim().takeIf { it.isNotEmpty() }
            }
            rawItems.filterNot { item ->
                item.isUser && (
                    item.queued ||
                        item.id in queuedIds ||
                        item.id in queuedRunIds ||
                        (item.optimistic && item.text.trim() in queuedRunTexts)
                    )
            }
        } else {
            rawItems
        }
        if (redactedSecretClientIds.isEmpty()) {
            deduped
        } else {
            deduped.map { item ->
                if (item.isUser && item.clientId != null && item.clientId in redactedSecretClientIds) {
                    item.copy(text = "•••••••• (submitted securely)")
                } else {
                    item
                }
            }
        }
    }

    val activeQuota: ActiveQuotaStatus? by lazy(LazyThreadSafetyMode.NONE) {
        QuotaStatusResolver.resolve(
            engine = engine,
            settings = agentSettings,
            usage = agentUsage,
        )
    }

    val activeQuotaBannerKey: String
        get() {
            val inst = when (engine) {
                ChatEngines.GEMINI -> agentSettings?.gemini?.instanceId.orEmpty()
                ChatEngines.KIRO -> agentSettings?.kiro?.instanceId.orEmpty()
                ChatEngines.CODEX -> agentSettings?.codex?.instanceId.orEmpty()
                else -> "claude"
            }
            return "$engine:$inst"
        }

    val showQuotaSwitchBanner: Boolean
        get() {
            val q = activeQuota ?: return false
            return q.isNearLimit && dismissedQuotaBannerKey != activeQuotaBannerKey
        }

    /**
     * Native T3 cards docked above the composer. Only server-reported requests are shown:
     * secrets never travel as chat messages, so there is no text-heuristic secret card.
     */
    val visiblePendingInputs: List<PendingUserRequest> by lazy(LazyThreadSafetyMode.NONE) {
        val visible = PendingInputParser.visible(pendingRequests, dismissedRequestIds)
        if (focusedRequestKey == null) visible else visible.sortedByDescending { it.key == focusedRequestKey }
    }

    val visibleSecretRequest: PendingUserRequest?
        get() = visiblePendingInputs.firstOrNull()?.takeIf { it.kind == PendingRequestKind.SECRET }

    val visiblePendingQuestion: PendingUserRequest?
        get() = visiblePendingInputs.firstOrNull()?.takeIf { it.kind == PendingRequestKind.QUESTION }

    /** A question hidden via `Later` / `×` that is still unanswered (drives the reopen pill). */
    val dismissedPendingQuestion: PendingUserRequest?
        get() = pendingRequests.firstOrNull { it.kind == PendingRequestKind.QUESTION && it.key in dismissedRequestIds }

    /** First active remote browser handoff session to show as an inline card above the composer. */
    val visibleBrowserHandoff: BrowserHandoffSession?
        get() = browserHandoffs.firstOrNull { it.isActive }

    /** Currently opened full-screen remote browser handoff session (when user tapped Take Control). */
    val activeBrowserHandoff: BrowserHandoffSession?
        get() = activeBrowserHandoffId?.let { id -> browserHandoffs.firstOrNull { it.id == id && it.isActive } }

    val displayQueuedRuns: List<QueuedRunItem> by lazy(LazyThreadSafetyMode.NONE) {
        if (t3QueuedRuns.isEmpty() && (!running || queuedIds.isEmpty())) {
            emptyList()
        } else {
            val combined = mutableListOf<QueuedRunItem>()
            combined.addAll(t3QueuedRuns)
            val coveredTexts = t3QueuedRuns.mapTo(HashSet()) { it.text.trim() }
            val coveredIds = t3QueuedRuns.mapTo(HashSet()) { it.id }
            if (running && queuedIds.isNotEmpty()) {
                for (msg in messages) {
                    if (msg.isUser && (msg.queued || msg.id in queuedIds)) {
                        if (msg.id !in coveredIds && (msg.text.trim().isEmpty() || msg.text.trim() !in coveredTexts)) {
                            combined.add(
                                QueuedRunItem(
                                    id = msg.id,
                                    text = msg.text,
                                    createdAt = msg.createdAt,
                                    attachmentCount = (msg.attachments?.size ?: 0) + (msg.jobAttachments?.size ?: 0),
                                    jobAttachments = msg.jobAttachments.orEmpty(),
                                    source = QueuedRunSource.LOCAL_CHAT_QUEUE,
                                    localMessage = msg,
                                ),
                            )
                        }
                    }
                }
            }
            combined
        }
    }

    /** True only when a parent turn is actively running (so a new message will queue behind it). */
    val canQueueMessages: Boolean
        get() = running && busyKind != ChatBusyKinds.WAITING_FOR_CHILDREN

    val canSend: Boolean
        get() = (
            draft.isNotBlank() ||
                pendingAttachments.isNotEmpty() ||
                pendingJobAttachments.isNotEmpty() ||
                quotedCitations.isNotEmpty()
            ) && uploadingCount == 0

    val hasActiveDraft: Boolean
        get() = draft.isNotBlank() ||
            pendingAttachments.isNotEmpty() ||
            pendingJobAttachments.isNotEmpty() ||
            quotedCitations.isNotEmpty() ||
            uploadingCount > 0

    val modelChipLabel: String
        get() {
            val s = agentSettings ?: return ChatLogic.formatEngineLabel(engine)
            return when (engine) {
                ChatEngines.CLAUDE -> {
                    val modelLabel = s.claude.models.firstOrNull { it.id == s.claude.model }?.label
                    ChatLogic.formatComposerChipLabel(
                        engine = ChatEngines.CLAUDE,
                        modelId = s.claude.model,
                        modelLabel = modelLabel,
                        effort = s.claude.effort,
                    )
                }
                ChatEngines.KIRO -> {
                    val modelObj = s.kiro.models.firstOrNull { it.id == s.kiro.model }
                    val supportsEffort = modelObj?.efforts?.isNotEmpty() == true
                    val base = ChatLogic.formatComposerChipLabel(
                        engine = ChatEngines.KIRO,
                        modelId = s.kiro.model,
                        modelLabel = modelObj?.label,
                        effort = if (supportsEffort) s.kiro.reasoningEffort else null,
                    )
                    val modeTag = s.kiro.mode.takeIf { it.isNotBlank() && !it.equals("vibe", ignoreCase = true) }
                        ?.let { ChatLogic.shortModeLabel(it) }
                    if (!modeTag.isNullOrBlank()) "$base · $modeTag" else base
                }
                ChatEngines.CODEX -> {
                    val modelObj = s.codex.models.firstOrNull { it.id == s.codex.model }
                    val supportsEffort = modelObj?.efforts?.isNotEmpty() != false
                    val base = ChatLogic.formatComposerChipLabel(
                        engine = ChatEngines.CODEX,
                        modelId = s.codex.model,
                        modelLabel = modelObj?.label,
                        effort = if (supportsEffort) s.codex.reasoningEffort else null,
                    )
                    if (s.codex.fastMode || s.codex.serviceTier.equals("priority", ignoreCase = true)) {
                        "$base · Fast"
                    } else {
                        base
                    }
                }
                else -> {
                    val modelLabel = s.gemini.models.firstOrNull { it.id == s.gemini.model }?.label
                    ChatLogic.formatComposerChipLabel(
                        engine = ChatEngines.GEMINI,
                        modelId = s.gemini.model,
                        modelLabel = modelLabel,
                        effort = s.gemini.thoughtLevel,
                    )
                }
            }
        }
}

/**
 * Pure state reducer for ChatScreen so every optimistic send, steer, SSE update, and pagination
 * transition is deterministic and unit-testable.
 */
object ChatReducer {

    private fun deriveQueuedIds(messages: List<ChatMessage>, running: Boolean): Set<String> {
        if (!running) return emptySet()
        return messages.filter { it.isUser && it.queued }.mapTo(LinkedHashSet()) { it.id }
    }

    /** True when [id] is already a finished message, which a late streaming snapshot must not reopen. */
    private fun isCompleted(messages: List<ChatMessage>, id: String): Boolean =
        messages.any { it.id == id && it.status == ChatStatuses.DONE && !it.pushSeeded }

    private fun stripStaleStreaming(messages: List<ChatMessage>, keepId: String? = null): List<ChatMessage> {
        if (messages.none { it.isStreaming && it.id != keepId }) return messages
        return messages.filterNot { it.isStreaming && it.id != keepId }
    }

    private fun advanceEventId(current: Long?, incoming: Long?): Long? = when {
        incoming == null -> current
        current == null -> incoming
        incoming > current -> incoming
        else -> current
    }

    /**
     * Apply an immediate FCM push-seeded message (`pushSeeded = true`) to live UI state so the
     * reply is visible at frame 0 even before the background HTTP sync completes. Never downgrades
     * an already-authoritative message with the same ID.
     */
    fun onPushSeed(
        state: ChatUiState,
        seed: ChatMessage,
        running: Boolean?,
    ): ChatUiState {
        if (seed.id in state.deletedIds) return state
        val base = if (running == false) {
            stripStaleStreaming(state.messages, keepId = seed.id)
        } else {
            state.messages
        }
        val nextMessages = ChatLogic.withoutDeleted(ChatLogic.upsertPushSeedMessage(base, seed), state.deletedIds)
        val nextEngine = if (seed.isAssistant) ChatEngines.normalize(seed.engine) else state.engine
        val nextRunning = running ?: state.running
        return state.copy(
            messages = nextMessages,
            engine = nextEngine,
            running = nextRunning,
            busyKind = if (nextRunning) state.busyKind else null,
            busyReason = if (nextRunning) state.busyReason else null,
            busySince = if (nextRunning) state.busySince else null,
            backgroundTasks = if (nextRunning) state.backgroundTasks else emptyList(),
            activeProgress = if (nextRunning) state.activeProgress else null,
            queuedIds = deriveQueuedIds(nextMessages, nextRunning),
            loadingInitial = false,
            error = null,
        )
    }

    private fun ChatUiState.withoutDeleted(ids: Set<String>): ChatUiState {
        val all = if (ids.isEmpty()) deletedIds else deletedIds + ids
        if (all.isEmpty()) return this
        val hits = searchHits.filterNot { it.messageId in all }
        val clearEdit = editingQueuedMessageId?.let { it in all } == true ||
            editingState?.messageId?.let { it in all } == true
        return copy(
            deletedIds = all,
            messages = ChatLogic.withoutDeleted(messages, all),
            queuedIds = queuedIds - all,
            replyTo = replyTo?.takeUnless { it.id in all },
            quotedCitations = quotedCitations.filterNot { it.messageId in all },
            editingState = if (clearEdit) null else editingState,
            editingQueuedMessageId = if (clearEdit) null else editingQueuedMessageId,
            newDividerAfterMessageId = newDividerAfterMessageId?.takeUnless { it in all },
            searchHits = hits,
            activeSearchHitIndex = hits.indexOfFirst { it.messageId == activeSearchMessageId }
                .takeIf { it >= 0 } ?: activeSearchHitIndex.coerceAtMost(hits.lastIndex),
        )
    }

    /** Apply server reaction lists, then any local picks still in flight on top. */
    private fun ChatUiState.withReactionSync(server: Map<String, List<String>> = emptyMap()): ChatUiState {
        val all = if (pendingReactions.isEmpty()) server else server + pendingReactions
        val next = ChatLogic.withReactions(messages, all)
        return if (next === messages) this else copy(messages = next)
    }

    fun onReactionToggled(state: ChatUiState, messageId: String, reactions: List<String>): ChatUiState =
        state.copy(pendingReactions = state.pendingReactions + (messageId to reactions)).withReactionSync()

    fun onReactionSettled(state: ChatUiState, messageId: String, reactions: List<String>): ChatUiState =
        state.copy(pendingReactions = state.pendingReactions - messageId).withReactionSync(mapOf(messageId to reactions))

    fun onMessagesLoaded(
        state: ChatUiState,
        response: ChatMessagesResponse,
        optimisticSteeredIds: Set<String> = emptySet(),
    ): ChatUiState {
        val sameBoot = state.sseServerId == null || response.serverId == null || state.sseServerId == response.serverId
        val staleBySeq = sameBoot &&
            state.lastSseEventId != null &&
            response.lastEventId != null &&
            response.lastEventId < state.lastSseEventId
        if (staleBySeq) {
            // Live SSE already delivered newer events from this server boot: backfill any missing
            // history (or reconcile pushSeeded copies) without clobbering live state or deleting
            // newer SSE messages.
            val byId = state.messages.associateBy { it.id }
            val existingClientIds = state.messages.mapNotNullTo(HashSet()) { it.clientId?.takeIf { c -> c.isNotEmpty() } }
            val additions = response.messages.filter { incoming ->
                val existing = byId[incoming.id]
                when {
                    existing != null -> existing.pushSeeded || existing.optimistic
                    !incoming.clientId.isNullOrEmpty() && incoming.clientId in existingClientIds -> false
                    else -> true
                }
            }
            val merged = if (additions.isEmpty()) {
                state.messages
            } else {
                ChatLogic.preserveOptimisticSteers(
                    ChatLogic.mergeDeltaMessages(state.messages, additions),
                    optimisticSteeredIds,
                )
            }
            return state.copy(
                messages = merged,
                hasMore = state.hasMore || response.hasMore,
                loadingInitial = false,
                error = null,
                sseServerId = state.sseServerId ?: response.serverId?.takeIf { it.isNotBlank() },
            ).withoutDeleted(response.deletedIds).withReactionSync()
        }

        val preserveInFlightSend = state.sendingCount > 0 && !response.running
        val effectiveRunning = if (preserveInFlightSend) state.running else response.running
        val baseMerged = if (response.delta && response.afterFound == true) {
            ChatLogic.mergeDeltaMessages(state.messages, response.messages)
        } else {
            ChatLogic.mergeChatMessages(state.messages, response.messages)
        }
        val withStreaming = if (response.running && response.streaming != null && !isCompleted(baseMerged, response.streaming.id)) {
            val streamMsg = response.streaming.copy(
                status = ChatStatuses.STREAMING,
                progress = ChatLogic.mergeProgress(state.activeProgress, response.progress),
                optimistic = false,
            )
            ChatLogic.upsertChatMessage(stripStaleStreaming(baseMerged, keepId = streamMsg.id), streamMsg)
        } else if (!effectiveRunning) {
            stripStaleStreaming(baseMerged)
        } else {
            baseMerged
        }
        val merged = ChatLogic.preserveOptimisticSteers(
            withStreaming,
            optimisticSteeredIds,
        )
        val nextHasMore = if (response.delta && response.afterFound == true) {
            state.hasMore || response.hasMore
        } else {
            response.hasMore
        }
        val nextProgress = when {
            preserveInFlightSend -> state.activeProgress
            effectiveRunning -> ChatLogic.mergeProgress(state.activeProgress, response.progress)
            else -> null
        }
        // A message fetch can finish after a newer handoff was delivered on the stream.
        val staleHandoff = sameBoot && state.handoffEventId != null && response.lastEventId != null &&
            response.lastEventId < state.handoffEventId
        val withHandoffs = if (!staleHandoff && response.browserHandoffs != null) {
            onBrowserHandoffsLoaded(state, response.browserHandoffs)
        } else state
        val nextServerId = response.serverId?.takeIf { it.isNotBlank() } ?: state.sseServerId
        val nextEventId = if (response.serverId != null && state.sseServerId != null && response.serverId != state.sseServerId) {
            response.lastEventId
        } else {
            advanceEventId(state.lastSseEventId, response.lastEventId)
        }
        return withHandoffs.copy(
            messages = merged,
            queuedIds = if (preserveInFlightSend) state.queuedIds else deriveQueuedIds(merged, effectiveRunning),
            engine = ChatEngines.normalize(response.engine),
            running = effectiveRunning,
            captainStatus = response.userStatusUpdate?.takeIf { response.t3CaptainsEnabled && it.isNotBlank() },
            busyKind = if (preserveInFlightSend) state.busyKind else if (effectiveRunning) response.busyKind else null,
            busyReason = if (preserveInFlightSend) state.busyReason else if (effectiveRunning) response.busyReason else null,
            busySince = if (preserveInFlightSend) {
                state.busySince
            } else {
                resolveNextBusySince(
                    running = effectiveRunning,
                    incomingBusySince = response.busySince,
                    incomingProgress = nextProgress,
                    prevRunning = state.running,
                    prevBusySince = state.busySince,
                )
            },
            backgroundTasks = if (preserveInFlightSend) state.backgroundTasks else if (effectiveRunning) response.backgroundTasks else emptyList(),
            activeProgress = nextProgress,
            hasMore = nextHasMore,
            loadingInitial = false,
            error = null,
            lastSseEventId = nextEventId,
            sseServerId = nextServerId,
        ).withThreads(response.threads, response.threadsRev, response.ts, restart = !sameBoot)
            .withoutDeleted(response.deletedIds).withReactionSync(response.messageReactions)
    }

    fun onOlderMessagesLoaded(
        state: ChatUiState,
        older: List<ChatMessage>,
        hasMore: Boolean,
        deletedIds: Set<String> = emptySet(),
        messageReactions: Map<String, List<String>> = emptyMap(),
    ): ChatUiState = state.copy(
        messages = ChatLogic.prependOlderMessages(older, state.messages),
        hasMore = hasMore,
        loadingOlder = false,
    ).withoutDeleted(deletedIds).withReactionSync(messageReactions)

    fun onAttachJob(
        state: ChatUiState,
        job: ChatJobAttachment,
        requestFocus: Boolean = true,
    ): ChatUiState {
        val deduped = state.pendingJobAttachments.filterNot { it.key == job.key }
        val updated = (deduped + job).takeLast(MAX_JOB_ATTACHMENTS)
        return state.copy(
            pendingJobAttachments = updated,
            pendingFocusComposer = state.pendingFocusComposer || requestFocus,
            error = null,
        )
    }

    fun onRemoveJobAttachment(
        state: ChatUiState,
        profile: String,
        jobId: Long,
    ): ChatUiState {
        val targetKey = ChatJobAttachment(profile = profile, jobId = jobId).key
        val next = state.pendingJobAttachments.filterNot { it.key == targetKey }
        if (next.size == state.pendingJobAttachments.size) return state
        return state.copy(pendingJobAttachments = next)
    }

    fun onClearJobAttachments(state: ChatUiState): ChatUiState =
        if (state.pendingJobAttachments.isEmpty()) state else state.copy(pendingJobAttachments = emptyList())

    fun onOptimisticSend(
        state: ChatUiState,
        optUser: ChatMessage,
        clearComposer: Boolean,
    ): ChatUiState {
        val startsNewTurnNow = !state.canQueueMessages
        val nextMessages = state.messages + optUser
        val nextSendingCount = state.sendingCount + 1
        return state.copy(
            messages = nextMessages,
            queuedIds = if (optUser.queued) state.queuedIds + optUser.id else state.queuedIds,
            sending = true,
            sendingCount = nextSendingCount,
            running = true,
            busyKind = if (startsNewTurnNow) ChatBusyKinds.RUNNING else state.busyKind,
            busyReason = if (startsNewTurnNow) null else state.busyReason,
            backgroundTasks = if (startsNewTurnNow) emptyList() else state.backgroundTasks,
            activeProgress = if (startsNewTurnNow) {
                ChatProgress(engine = state.engine, started = optUser.createdAt, steps = emptyList())
            } else {
                state.activeProgress
            },
            draft = if (clearComposer) "" else state.draft,
            pendingAttachments = if (clearComposer) emptyList() else state.pendingAttachments,
            pendingJobAttachments = if (clearComposer) emptyList() else state.pendingJobAttachments,
            editingState = if (clearComposer) null else state.editingState,
            editingQueuedMessageId = if (clearComposer) null else state.editingQueuedMessageId,
            replyTo = if (clearComposer) null else state.replyTo,
            quotedCitations = if (clearComposer) emptyList() else state.quotedCitations,
            newDividerAfterMessageId = null,
            unreadCount = 0,
            error = null,
        )
    }

    fun onSendSuccess(
        state: ChatUiState,
        optUserId: String,
        response: ChatSendResponse,
        optimisticSteeredIds: Set<String> = emptySet(),
    ): ChatUiState {
        val confirmed = buildList {
            add(response.userMessage)
            response.assistantMessage?.let { add(it) }
        }
        val withoutOpt = state.messages.filterNot { it.id == optUserId }
        val nonOptimistic = withoutOpt.filterNot { it.optimistic }
        val nextMessages = ChatLogic.preserveOptimisticSteers(
            ChatLogic.mergeChatMessages(withoutOpt, nonOptimistic + ChatLogic.withoutDeleted(confirmed, state.deletedIds)),
            optimisticSteeredIds,
        )
        val nextSendingCount = (state.sendingCount - 1).coerceAtLeast(0)
        return state.copy(
            messages = nextMessages,
            queuedIds = deriveQueuedIds(nextMessages, response.running),
            engine = ChatEngines.normalize(response.engine),
            running = response.running,
            activeProgress = if (response.running) state.activeProgress else null,
            sending = nextSendingCount > 0,
            sendingCount = nextSendingCount,
        )
    }

    fun onSendFailure(
        state: ChatUiState,
        optUserId: String,
        wasRunning: Boolean,
        restoreComposer: Boolean,
        restoreDraft: String,
        restoreAttachments: List<ChatAttachment>,
        restoreEdit: EditingMessageState?,
        restoreReply: ChatReplyRef?,
        error: String,
        restoreEditingQueuedId: String? = null,
        restoreCitations: List<QuotedCitation> = emptyList(),
        restoreJobAttachments: List<ChatJobAttachment> = emptyList(),
    ): ChatUiState {
        val nextMessages = state.messages.filterNot { it.id == optUserId }
        val nextSendingCount = (state.sendingCount - 1).coerceAtLeast(0)
        val nextRunning = if (!wasRunning && nextSendingCount == 0) false else state.running
        return state.copy(
            messages = nextMessages,
            queuedIds = deriveQueuedIds(nextMessages, nextRunning),
            draft = if (restoreComposer) restoreDraft else state.draft,
            pendingAttachments = if (restoreComposer) restoreAttachments else state.pendingAttachments,
            pendingJobAttachments = if (restoreComposer) restoreJobAttachments else state.pendingJobAttachments,
            editingState = if (restoreComposer) restoreEdit else state.editingState,
            editingQueuedMessageId = if (restoreComposer) restoreEditingQueuedId else state.editingQueuedMessageId,
            replyTo = if (restoreComposer) restoreReply else state.replyTo,
            quotedCitations = if (restoreComposer) restoreCitations else state.quotedCitations,
            running = nextRunning,
            activeProgress = if (!nextRunning) null else state.activeProgress,
            sending = nextSendingCount > 0,
            sendingCount = nextSendingCount,
            error = error,
        )
    }

    fun onOptimisticSteer(
        state: ChatUiState,
        messageId: String,
    ): ChatUiState {
        val targetText = state.messages.firstOrNull { it.id == messageId }?.text?.trim().orEmpty()
        val nextT3Queue = if (state.t3QueuedRuns.isEmpty()) {
            state.t3QueuedRuns
        } else {
            state.t3QueuedRuns.filterNot { q ->
                q.id == messageId || (targetText.isNotEmpty() && q.text.trim() == targetText)
            }
        }
        return state.copy(
            messages = ChatLogic.applyOptimisticSteer(state.messages, messageId),
            queuedIds = state.queuedIds - messageId,
            t3QueuedRuns = nextT3Queue,
            error = null,
        )
    }

    fun onSteerSuccess(
        state: ChatUiState,
        response: ChatSteerResponse,
        optimisticSteeredIds: Set<String> = emptySet(),
    ): ChatUiState {
        val nextMessages = ChatLogic.preserveOptimisticSteers(
            ChatLogic.upsertChatMessage(state.messages, response.userMessage),
            optimisticSteeredIds,
        )
        val steeredText = response.userMessage.text.trim()
        val nextT3Queue = if (state.t3QueuedRuns.isEmpty()) {
            state.t3QueuedRuns
        } else {
            state.t3QueuedRuns.filterNot { q ->
                q.id == response.userMessage.id || (steeredText.isNotEmpty() && q.text.trim() == steeredText)
            }
        }
        return state.copy(
            messages = nextMessages,
            queuedIds = deriveQueuedIds(nextMessages, response.running),
            t3QueuedRuns = nextT3Queue,
            running = response.running,
            activeProgress = if (response.running) state.activeProgress else null,
        )
    }

    fun onQueueSteerSuccess(
        state: ChatUiState,
        queuedRunId: String,
        itemText: String,
        responseUserMessage: ChatMessage? = null,
        serverRunning: Boolean? = null,
        optimisticSteeredIds: Set<String> = emptySet(),
    ): ChatUiState {
        val nextRunning = serverRunning ?: state.running
        val trimmedText = itemText.trim()
        val updatedMessages = when {
            responseUserMessage != null -> ChatLogic.upsertChatMessage(state.messages, responseUserMessage)
            else -> {
                val matchedLocal = state.messages.firstOrNull { msg ->
                    msg.isUser && (msg.queued || msg.id in state.queuedIds) && (
                        msg.id == queuedRunId ||
                            (trimmedText.isNotEmpty() && msg.text.trim() == trimmedText)
                        )
                }
                if (matchedLocal != null) {
                    ChatLogic.applyOptimisticSteer(state.messages, matchedLocal.id)
                } else {
                    state.messages
                }
            }
        }
        val nextMessages = ChatLogic.preserveOptimisticSteers(updatedMessages, optimisticSteeredIds)
        return state.copy(
            messages = nextMessages,
            queuedIds = deriveQueuedIds(nextMessages, nextRunning),
            t3QueuedRuns = state.t3QueuedRuns.filterNot { it.id == queuedRunId },
            queueBusyIds = state.queueBusyIds - queuedRunId,
            running = nextRunning,
            activeProgress = if (nextRunning) state.activeProgress else null,
            error = null,
        )
    }

    fun onSteerFailure(
        state: ChatUiState,
        messageId: String,
        fallbackUserMessage: ChatMessage?,
        serverRunning: Boolean?,
        error: String,
        optimisticSteeredIds: Set<String> = emptySet(),
    ): ChatUiState {
        val nextRunning = serverRunning ?: state.running
        val restored = if (fallbackUserMessage != null) {
            ChatLogic.upsertChatMessage(state.messages, fallbackUserMessage)
        } else {
            ChatLogic.rollbackOptimisticSteer(state.messages, messageId, stillRunning = nextRunning)
        }
        val nextMessages = ChatLogic.preserveOptimisticSteers(restored, optimisticSteeredIds)
        return state.copy(
            messages = nextMessages,
            queuedIds = deriveQueuedIds(nextMessages, nextRunning),
            running = nextRunning,
            activeProgress = if (nextRunning) state.activeProgress else null,
            error = error,
        )
    }

    fun onMessageDeleted(
        state: ChatUiState,
        deletedId: String,
        serverQueuedIds: List<String>? = null,
        serverRunning: Boolean? = null,
    ): ChatUiState {
        val nextRunning = serverRunning ?: state.running
        val nextQueuedIds = serverQueuedIds?.toSet() ?: (state.queuedIds - deletedId)
        val reconciled = if (serverQueuedIds != null) {
            ChatLogic.reconcileQueuedMessages(
                current = state.messages,
                queuedIds = serverQueuedIds,
                running = nextRunning,
            )
        } else {
            state.messages
        }
        return state.copy(
            messages = reconciled,
            queuedIds = if (nextRunning) nextQueuedIds else emptySet(),
            running = nextRunning,
            activeProgress = if (nextRunning) state.activeProgress else null,
        ).withoutDeleted(setOf(deletedId))
    }

    private fun ChatUiState.withThreads(
        rows: List<ChatBackgroundThread>,
        revision: Long,
        ts: Long,
        restart: Boolean = false,
    ): ChatUiState = when {
        restart || revision > threadsRev -> copy(threads = rows, threadsRev = revision, threadsUpdatedAt = ts)
        revision == threadsRev && ts > threadsUpdatedAt -> copy(threadsUpdatedAt = ts)
        else -> this
    }

    fun onSseEvent(
        state: ChatUiState,
        event: ChatSseEvent,
        optimisticSteeredIds: Set<String> = emptySet(),
        isNearBottom: Boolean = true,
    ): ChatUiState = when (event) {
        is ChatSseEvent.Snapshot -> {
            val mergedProgress = if (event.running) {
                ChatLogic.mergeProgress(state.activeProgress, event.progress)
            } else {
                null
            }
            val baseMsgs = if (event.running && event.streaming != null && !isCompleted(state.messages, event.streaming.id)) {
                val streamMsg = event.streaming.copy(
                    status = ChatStatuses.STREAMING,
                    progress = mergedProgress,
                    optimistic = false,
                )
                ChatLogic.upsertChatMessage(stripStaleStreaming(state.messages, keepId = streamMsg.id), streamMsg)
            } else if (!event.running) {
                stripStaleStreaming(state.messages)
            } else {
                state.messages
            }
            val reconciled = ChatLogic.reconcileQueuedMessages(
                current = baseMsgs,
                queuedIds = event.queuedIds,
                running = event.running,
                optimisticSteeredIds = optimisticSteeredIds,
            )
            // Snapshots precede replay and reset the sequence after a server restart.
            val withHandoffs = event.browserHandoffs?.let { onBrowserHandoffsLoaded(state, it) } ?: state
            withHandoffs.copy(
                engine = ChatEngines.normalize(event.engine),
                running = event.running,
                busyKind = if (event.running) event.busyKind else null,
                busyReason = if (event.running) event.busyReason else null,
                captainStatus = event.captainStatus,
                busySince = resolveNextBusySince(
                    running = event.running,
                    incomingBusySince = event.busySince,
                    incomingProgress = mergedProgress,
                    prevRunning = state.running,
                    prevBusySince = state.busySince,
                ),
                backgroundTasks = if (event.running) event.backgroundTasks else emptyList(),
                activeProgress = mergedProgress,
                messages = reconciled,
                queuedIds = if (event.running) event.queuedIds.toSet() else emptySet(),
                t3QueuedRuns = event.queuedRuns ?: state.t3QueuedRuns,
                pendingRequests = event.pendingInputs ?: state.pendingRequests,
                handoffEventId = event.lastEventId,
                lastSseEventId = event.lastEventId,
                sseServerId = event.serverId ?: state.sseServerId,
            ).withThreads(
                event.threads, event.threadsRev, event.ts,
                restart = event.serverId != null && state.sseServerId != null && event.serverId != state.sseServerId,
            ).withoutDeleted(event.deletedIds).withReactionSync(event.messageReactions)
        }

        is ChatSseEvent.Threads -> {
            val updated = state.withThreads(event.threads, event.threadsRev, event.ts)
            val nextId = advanceEventId(state.lastSseEventId, event.eventId)
            if (nextId == updated.lastSseEventId) updated else updated.copy(lastSseEventId = nextId)
        }

        is ChatSseEvent.BrowserHandoff -> {
            if (event.eventId != null && state.handoffEventId != null && event.eventId <= state.handoffEventId) {
                state
            } else {
                onBrowserHandoffsLoaded(state, event.sessions).copy(
                    handoffEventId = event.eventId,
                    lastSseEventId = advanceEventId(state.lastSseEventId, event.eventId),
                )
            }
        }

        is ChatSseEvent.PendingInputs -> {
            val updated = onPendingInputs(state, event.inputs, event.backgroundTasks)
            val nextEvId = advanceEventId(updated.lastSseEventId, event.eventId)
            if (nextEvId == updated.lastSseEventId) updated else updated.copy(lastSseEventId = nextEvId)
        }

        is ChatSseEvent.Queue -> {
            val nextEvId = advanceEventId(state.lastSseEventId, event.eventId)
            if (event.items == state.t3QueuedRuns && nextEvId == state.lastSseEventId) {
                state
            } else {
                state.copy(t3QueuedRuns = event.items, lastSseEventId = nextEvId)
            }
        }

        is ChatSseEvent.Message -> {
            val existing = state.messages.firstOrNull { it.id == event.message.id }
            val hadCompletedMessage = existing != null && !existing.isStreaming
            val nextEngine = event.engine?.let { ChatEngines.normalize(it) } ?: state.engine
            val nextProgress = when {
                !event.running -> null
                event.hasProgressField -> ChatLogic.mergeProgress(state.activeProgress, event.progress)
                else -> state.activeProgress
            }
            val cleanedCurrent = if (!event.running) {
                stripStaleStreaming(state.messages, keepId = event.message.id)
            } else {
                state.messages
            }
            val nextMessages = ChatLogic.preserveOptimisticSteers(
                ChatLogic.withoutDeleted(
                    ChatLogic.upsertChatMessage(cleanedCurrent, event.message, event.removedMessageId),
                    state.deletedIds,
                ),
                optimisticSteeredIds,
            )
            val shouldIncrementUnread = event.message.id !in state.deletedIds && !isNearBottom &&
                !hadCompletedMessage &&
                event.message.role == ChatRoles.ASSISTANT &&
                event.message.status == ChatStatuses.DONE
            state.copy(
                engine = nextEngine,
                running = event.running,
                busyKind = if (event.running) state.busyKind else null,
                busyReason = if (event.running) state.busyReason else null,
                busySince = if (event.running) state.busySince else null,
                backgroundTasks = if (event.running) state.backgroundTasks else emptyList(),
                activeProgress = nextProgress,
                messages = nextMessages,
                queuedIds = deriveQueuedIds(nextMessages, event.running),
                unreadCount = if (shouldIncrementUnread) state.unreadCount + 1 else state.unreadCount,
                lastSseEventId = advanceEventId(state.lastSseEventId, event.eventId),
            ).withReactionSync()
        }

        is ChatSseEvent.MessageReaction -> {
            // Our own taps settle from the HTTP reply, so an echo never undoes a newer local pick.
            val server = if (event.id in state.pendingReactions) emptyMap() else mapOf(event.id to event.reactions)
            state.copy(lastSseEventId = advanceEventId(state.lastSseEventId, event.eventId)).withReactionSync(server)
        }

        is ChatSseEvent.Delta -> {
            val nextEngine = event.engine?.let { ChatEngines.normalize(it) } ?: state.engine
            val nextEvId = advanceEventId(state.lastSseEventId, event.eventId)
            val existingIdx = state.messages.indexOfLast { it.id == event.id }
            val existing = if (existingIdx >= 0) state.messages[existingIdx] else null
            // Never overwrite an already-completed message with a late delta.
            if (event.id in state.deletedIds || (existing != null && !existing.isStreaming && existing.status == ChatStatuses.DONE)) {
                if (nextEvId == state.lastSseEventId) state else state.copy(lastSseEventId = nextEvId)
            } else {
                val createdAt = when {
                    existing != null && existing.createdAt > 0.0 -> existing.createdAt
                    event.createdAt > 0.0 -> event.createdAt
                    else -> (state.messages.maxOfOrNull { it.createdAt } ?: 0.0) + 0.001
                }
                val mergedRenders = if (event.htmlRenders.isNotEmpty()) {
                    event.htmlRenders
                } else {
                    existing?.htmlRenders.orEmpty()
                }
                val nextReplyTo = event.replyTo?.takeIf { it.isNotBlank() }?.let { JsonPrimitive(it) }
                    ?: existing?.replyTo
                val nextProgress = state.activeProgress ?: existing?.progress
                val streamMsg = ChatMessage(
                    id = event.id,
                    role = ChatRoles.ASSISTANT,
                    engine = nextEngine,
                    text = event.text,
                    createdAt = createdAt,
                    status = ChatStatuses.STREAMING,
                    replyTo = nextReplyTo,
                    progress = nextProgress,
                    htmlRenders = mergedRenders,
                    optimistic = false,
                )
                val hasStaleStreaming = state.messages.any { it.isStreaming && it.id != event.id }
                if (existing != null && !hasStaleStreaming && existing == streamMsg &&
                    state.engine == nextEngine && state.running == event.running &&
                    nextEvId == state.lastSseEventId
                ) {
                    state
                } else {
                    val nextMessages = when {
                        existing != null && !hasStaleStreaming && createdAt == existing.createdAt -> {
                            // Fast path: O(N) single-slot replacement without resorting the timeline.
                            ArrayList(state.messages).apply { this[existingIdx] = streamMsg }
                        }
                        existing == null && !hasStaleStreaming &&
                            (state.messages.isEmpty() || createdAt >= state.messages.last().createdAt) -> {
                            // Fast path: append new tail streaming message without resorting.
                            ArrayList<ChatMessage>(state.messages.size + 1).apply {
                                addAll(state.messages)
                                add(streamMsg)
                            }
                        }
                        else -> ChatLogic.upsertChatMessage(
                            stripStaleStreaming(state.messages, keepId = event.id),
                            streamMsg,
                        )
                    }
                    state.copy(
                        engine = nextEngine,
                        running = event.running,
                        // New text means the agent is writing again, not waiting on background work.
                        busyKind = if (state.busyKind == ChatBusyKinds.WAITING_FOR_CHILDREN) {
                            ChatBusyKinds.RUNNING
                        } else {
                            state.busyKind
                        },
                        busyReason = if (state.busyKind == ChatBusyKinds.WAITING_FOR_CHILDREN) null else state.busyReason,
                        messages = nextMessages,
                        lastSseEventId = nextEvId,
                    )
                }
            }
        }

        is ChatSseEvent.Progress -> {
            // A new step means the agent is working again, not waiting on background work.
            val lastStep = event.progress?.steps?.lastOrNull()
            val resumed = state.busyKind == ChatBusyKinds.WAITING_FOR_CHILDREN &&
                lastStep != null && lastStep != state.activeProgress?.steps?.lastOrNull()
            state.copy(
                running = event.running,
                busyKind = when {
                    !event.running -> null
                    resumed -> ChatBusyKinds.RUNNING
                    else -> state.busyKind
                },
                busyReason = if (event.running && !resumed) state.busyReason else null,
                busySince = if (event.running) state.busySince else null,
                backgroundTasks = if (event.running) state.backgroundTasks else emptyList(),
                activeProgress = if (event.running) {
                    ChatLogic.mergeProgress(state.activeProgress, event.progress)
                } else {
                    null
                },
                queuedIds = if (event.running) state.queuedIds else emptySet(),
                lastSseEventId = advanceEventId(state.lastSseEventId, event.eventId),
            )
        }

        is ChatSseEvent.MessageDeleted -> {
            val updated = onMessageDeleted(
                state = state,
                deletedId = event.id,
            )
            val nextEvId = advanceEventId(updated.lastSseEventId, event.eventId)
            if (nextEvId == updated.lastSseEventId) updated else updated.copy(lastSseEventId = nextEvId)
        }

        is ChatSseEvent.State -> {
            val baseMsgs = if (!event.running) stripStaleStreaming(state.messages) else state.messages
            val reconciled = ChatLogic.reconcileQueuedMessages(
                current = baseMsgs,
                queuedIds = event.queuedIds,
                running = event.running,
                optimisticSteeredIds = optimisticSteeredIds,
            )
            val nextProgress = if (event.running) state.activeProgress else null
            state.copy(
                engine = event.engine?.let { ChatEngines.normalize(it) } ?: state.engine,
                running = event.running,
                busyKind = if (event.running) event.busyKind else null,
                busyReason = if (event.running) event.busyReason else null,
                captainStatus = event.captainStatus,
                busySince = resolveNextBusySince(
                    running = event.running,
                    incomingBusySince = event.busySince,
                    incomingProgress = nextProgress,
                    prevRunning = state.running,
                    prevBusySince = state.busySince,
                ),
                backgroundTasks = if (event.running) event.backgroundTasks else emptyList(),
                activeProgress = nextProgress,
                messages = reconciled,
                queuedIds = if (event.running) event.queuedIds.toSet() else emptySet(),
                lastSseEventId = advanceEventId(state.lastSseEventId, event.eventId),
            )
        }
    }

    /**
     * Apply an authoritative pending-input scan (REST poll or SSE). Background agents from the scan
     * replace the list whenever the chat is busy, so they stay visible during the main agent's turn.
     */
    fun onPendingInputs(
        state: ChatUiState,
        inputs: List<PendingUserRequest>,
        backgroundTasks: List<ChatBackgroundTask>,
    ): ChatUiState {
        val activeKeys = inputs.mapTo(HashSet()) { it.key }
        val nextDismissed = state.dismissedRequestIds.filterTo(HashSet()) { it in activeKeys }
        val nextBg = if (state.running) backgroundTasks else state.backgroundTasks
        if (inputs == state.pendingRequests && nextBg == state.backgroundTasks && nextDismissed == state.dismissedRequestIds) {
            return state
        }
        return state.copy(
            pendingRequests = inputs,
            backgroundTasks = nextBg,
            dismissedRequestIds = nextDismissed,
            focusedRequestKey = state.focusedRequestKey?.takeIf { it in activeKeys },
        )
    }

    /** `Later` / `×` on a pending card: hide it locally (composer reverts to normal mode). */
    fun dismissPendingRequest(state: ChatUiState, requestKey: String): ChatUiState =
        if (requestKey.isBlank() || requestKey in state.dismissedRequestIds) state
        else state.copy(dismissedRequestIds = state.dismissedRequestIds + requestKey)

    /** Reopen a dismissed card that is still pending on the server. */
    fun reopenPendingRequest(state: ChatUiState, requestKey: String): ChatUiState =
        if (requestKey !in state.dismissedRequestIds) state
        else state.copy(dismissedRequestIds = state.dismissedRequestIds - requestKey)

    fun onBrowserHandoffsLoaded(
        state: ChatUiState,
        sessions: List<BrowserHandoffSession>,
    ): ChatUiState {
        val active = sessions.filter { it.id.isNotBlank() && it.isActive }
        val activeIds = active.mapTo(HashSet()) { it.id }
        val nextActiveId = state.activeBrowserHandoffId?.takeIf { it in activeIds }
        val nextBusy = state.handoffActionBusyIds.filterTo(HashSet()) { it in activeIds }
        return if (active == state.browserHandoffs &&
            nextActiveId == state.activeBrowserHandoffId &&
            nextBusy == state.handoffActionBusyIds
        ) {
            state
        } else {
            state.copy(
                browserHandoffs = active,
                activeBrowserHandoffId = nextActiveId,
                handoffActionBusyIds = nextBusy,
            )
        }
    }

    fun onNewChatSuccess(
        state: ChatUiState,
        response: ChatNewResponse,
    ): ChatUiState {
        val nonOptimistic = state.messages.filterNot { it.optimistic }
        val nextMessages = ChatLogic.mergeChatMessages(
            state.messages,
            nonOptimistic + response.boundaryMessage,
        )
        return state.copy(
            engine = ChatEngines.normalize(response.engine),
            running = response.running,
            busyKind = if (response.running) state.busyKind else null,
            busyReason = if (response.running) state.busyReason else null,
            busySince = if (response.running) state.busySince else null,
            backgroundTasks = if (response.running) state.backgroundTasks else emptyList(),
            activeProgress = if (response.running) state.activeProgress else null,
            messages = nextMessages,
            resetting = false,
            newDividerAfterMessageId = null,
            unreadCount = 0,
            error = null,
        )
    }

    private fun resolveNextBusySince(
        running: Boolean,
        incomingBusySince: Double?,
        incomingProgress: ChatProgress?,
        prevRunning: Boolean,
        prevBusySince: Double?,
        nowSec: Double = System.currentTimeMillis() / 1000.0,
    ): Double? {
        if (!running) return null
        ChatLogic.normalizeEpochSeconds(incomingBusySince)?.let { return it }
        if (ChatLogic.normalizeEpochSeconds(incomingProgress?.started) != null) return prevBusySince
        return if (prevRunning && prevBusySince != null) prevBusySince else nowSec
    }
}
