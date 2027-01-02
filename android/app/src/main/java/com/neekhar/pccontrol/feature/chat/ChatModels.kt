package com.neekhar.pccontrol.feature.chat

import androidx.compose.runtime.Immutable
import com.neekhar.pccontrol.core.storage.ChatBusySendMode
import com.neekhar.pccontrol.feature.jobs.JobSummary
import com.neekhar.pccontrol.feature.jobs.JobsProfileIds
import com.neekhar.pccontrol.feature.jobs.remoteTypeLabel
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

object ChatEngines {
    const val CLAUDE = "claude"
    const val GEMINI = "gemini"
    const val KIRO = "kiro"
    const val CODEX = "codex"

    /** Neutral engine of a member's chat: the server never says which model answered. */
    const val ASSISTANT = "assistant"

    fun normalize(raw: String?): String = when (raw?.trim()?.lowercase()) {
        GEMINI -> GEMINI
        KIRO -> KIRO
        CODEX -> CODEX
        ASSISTANT -> ASSISTANT
        else -> CLAUDE
    }
}

object ChatRoles {
    const val USER = "user"
    const val ASSISTANT = "assistant"
    const val SYSTEM = "system"
}

object ChatStatuses {
    const val PENDING = "pending"
    const val STREAMING = "streaming"
    const val DONE = "done"
    const val ERROR = "error"
}

@Immutable
@Serializable
data class ChatAttachment(
    val id: String,
    val name: String,
    @SerialName("mime_type") val mimeType: String = "application/octet-stream",
    @SerialName("size_bytes") val sizeBytes: Long = 0L,
    val kind: String = "file", // "image" | "video" | "file"
    val url: String = "",
    @SerialName("poster_url") val posterUrl: String? = null,
    @SerialName("duration_ms") val durationMs: Long? = null,
    val width: Int? = null,
    val height: Int? = null,
) {
    val isImage: Boolean get() = kind == "image"
    val isVideo: Boolean get() = !isImage && ChatFileFormat.isVideo(kind, mimeType, name)
}

/**
 * Structured job context attached to a Chat message (resolved live to full JD + fit signals on the server).
 */
@Immutable
@Serializable
data class ChatJobAttachment(
    val profile: String = JobsProfileIds.DEFAULT,
    @SerialName("job_id") val jobId: Long,
    val title: String = "",
    val company: String = "",
    val location: String = "",
    @SerialName("remote_type") val remoteType: String? = null,
    val salary: String = "",
    val score: Int? = null,
    val status: String = "",
    val url: String = "",
) {
    val normalizedProfile: String
        get() = JobsProfileIds.normalize(profile) ?: JobsProfileIds.DEFAULT

    val key: String
        get() = "$normalizedProfile:$jobId"

    val displayCompany: String
        get() = company.trim().ifEmpty { "Job #$jobId" }

    val displayTitle: String
        get() = title.trim().ifEmpty { "Job #$jobId" }

    val remoteLabel: String?
        get() = remoteTypeLabel(remoteType)

    /** Compact comp / location snippet for pending chips and message cards. */
    val metaLine: String
        get() = listOfNotNull(
            salary.trim().takeIf { it.isNotEmpty() },
            location.trim().takeIf { it.isNotEmpty() } ?: remoteLabel,
        ).joinToString(" · ")

    /** Lightweight [JobSummary] seed so tapping a card in Chat renders immediately while detail loads. */
    fun toSeedSummary(): JobSummary = JobSummary(
        id = jobId,
        companyName = company.trim().takeIf { it.isNotEmpty() },
        title = title.trim().takeIf { it.isNotEmpty() },
        location = location.trim().takeIf { it.isNotEmpty() },
        remoteType = remoteType?.trim()?.takeIf { it.isNotEmpty() },
        applyUrl = url.trim().takeIf { it.isNotEmpty() },
        salaryDisplay = salary.trim().takeIf { it.isNotEmpty() },
        fitScore = score?.toDouble(),
        status = status.trim().takeIf { it.isNotEmpty() },
    )
}

@Immutable
@Serializable
data class ChatReplyRef(
    val id: String,
    val role: String,
    val engine: String? = null,
    val text: String = "",
) {
    fun toJsonObject(): JsonObject = buildJsonObject {
        put("id", id)
        put("role", role)
        if (!engine.isNullOrBlank()) put("engine", engine)
        put("text", text)
    }
}

@Immutable
@Serializable
data class HtmlRenderPayload(
    val id: String = "",
    val title: String = "Visual",
    val html: String = "",
    val height: Int = 420,
)

@Immutable
@Serializable
data class ChatProgressStep(
    val t: Double = 0.0,
    val text: String = "",
    val kind: String? = null, // "reasoning" | "tool" | "text"
    val toolName: String? = null,
    val category: String? = null, // "read" | "edit" | "shell" | "search" | "web" | "mcp" | "other"
    val summary: String? = null,
    val fullText: String? = null,
    val command: String? = null,
    val output: String? = null,
    val startedAt: Double? = null,
    val elapsedMs: Long? = null,
    val status: String? = null, // "running" | "done" | "error"
) {
    val isReasoning: Boolean get() = kind.equals("reasoning", ignoreCase = true)
    val isTool: Boolean get() = kind.equals("tool", ignoreCase = true)
    val displayText: String get() = summary?.takeIf { it.isNotBlank() } ?: text
    val fullDisplayText: String get() = fullText?.trim()?.takeIf { it.isNotEmpty() } ?: displayText
}

@Immutable
@Serializable
data class ChatProgress(
    val engine: String? = null,
    val started: Double = 0.0,
    @SerialName("duration_s") val durationS: Double? = null,
    @SerialName("step_count") val stepCount: Int? = null,
    @SerialName("tool_count") val toolCount: Int? = null,
    @SerialName("reasoning_count") val reasoningCount: Int? = null,
    val steps: List<ChatProgressStep> = emptyList(),
)

@Serializable
data class ChatSearchMatchItem(
    val id: String,
    val role: String = ChatRoles.ASSISTANT,
    val engine: String = ChatEngines.CLAUDE,
    @SerialName("created_at") val createdAt: Double = 0.0,
    val snippet: String = "",
    @SerialName("match_count") val matchCount: Int = 1,
)

@Serializable
data class ChatSearchResponse(
    val query: String = "",
    val total: Int = 0,
    val matches: List<ChatSearchMatchItem> = emptyList(),
    val ts: Long = 0L,
)

@Immutable
data class ChatSearchHit(
    val messageId: String,
    val createdAt: Double,
    val matchCount: Int = 1,
    val loadedLocally: Boolean = true,
)

/**
 * Matches `/pc/api/chat/messages`, `/pc/api/chat/send`, `/pc/api/chat/steer`, and SSE `message` payloads.
 * `reply_to` may be either a legacy string message ID (on assistant messages) or a structured
 * [ChatReplyRef] JSON object (on user messages quoting another message), so it is decoded as [JsonElement].
 */
@Immutable
@Serializable
data class ChatMessage(
    val id: String,
    val role: String,
    val engine: String = ChatEngines.CLAUDE,
    val text: String = "",
    @SerialName("created_at") val createdAt: Double = 0.0,
    val status: String = ChatStatuses.DONE,
    val error: String? = null,
    @SerialName("client_id") val clientId: String? = null,
    @SerialName("reply_to") val replyTo: JsonElement? = null,
    val kind: String? = null,
    val attachments: List<ChatAttachment>? = null,
    @SerialName("job_attachments") val jobAttachments: List<ChatJobAttachment>? = null,
    val progress: ChatProgress? = null,
    val htmlRenders: List<HtmlRenderPayload> = emptyList(),
    val suggestions: List<String> = emptyList(),
    val optimistic: Boolean = false,
    val queued: Boolean = false,
    val steered: Boolean = false,
    @SerialName("push_seeded") val pushSeeded: Boolean = false,
    @SerialName("reply_deleted") val replyDeleted: Boolean = false,
    /** Emoji reactions, oldest first. Visual only: reacting never starts an agent turn. */
    val reactions: List<String> = emptyList(),
) {
    val canReact: Boolean get() = canOpenActions && !optimistic && id.isNotBlank()
    val canOpenActions: Boolean get() = (isUser || isAssistant) && !isStreaming && !isPending
    val canDelete: Boolean get() = canOpenActions && !optimistic && id.isNotBlank()
    val isUser: Boolean get() = role == ChatRoles.USER
    val isAssistant: Boolean get() = role == ChatRoles.ASSISTANT
    val isSystem: Boolean get() = role == ChatRoles.SYSTEM
    val isPending: Boolean get() = status == ChatStatuses.PENDING
    val isStreaming: Boolean get() = status == ChatStatuses.STREAMING
    val isError: Boolean get() = status == ChatStatuses.ERROR

    /** Extracts a structured quoted [ChatReplyRef], ignoring legacy string `reply_to` IDs. */
    fun replyRef(): ChatReplyRef? {
        val obj = replyTo as? JsonObject ?: return null
        val refId = (obj["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        val refRole = (obj["role"] as? JsonPrimitive)?.contentOrNull ?: ChatRoles.USER
        val refEngine = (obj["engine"] as? JsonPrimitive)?.contentOrNull
        val refText = (obj["text"] as? JsonPrimitive)?.contentOrNull ?: ""
        return ChatReplyRef(id = refId, role = refRole, engine = refEngine, text = refText)
    }

    /** Extracts a legacy string `reply_to` ID (used on assistant messages pointing to the triggering user message). */
    fun replyToLegacyId(): String? {
        val prim = replyTo as? JsonPrimitive ?: return null
        if (!prim.isString) return null
        return prim.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    }
}

/**
 * The one source of truth for what the chat shows as "busy". At most one indicator is ever on
 * screen: the live work log while [REPLYING], the quiet background-work card while [BACKGROUND].
 */
enum class ChatActivityPhase { IDLE, REPLYING, BACKGROUND }

object ChatBusyKinds {
    const val RUNNING = "running"
    const val WAITING_FOR_CHILDREN = "waiting_for_children"
    const val WAITING_FOR_INPUT = "waiting_for_input"
}

/** Values of [ChatBackgroundTask.kind] with their own wording; any other kind is a generic task. */
object ChatBackgroundTaskKinds {
    const val SUBAGENT = "subagent"
    const val COMMAND = "command"
    const val TIMER = "timer"
}

@Immutable
@Serializable
data class ChatBackgroundTask(
    @SerialName("task_id") val taskId: String? = null,
    val title: String = "",
    val kind: String? = null,
    @SerialName("thread_id") val threadId: String? = null,
    val link: String? = null,
    val model: String? = null,
    @SerialName("started_at") val startedAt: Double? = null,
    /** Child thread status from T3 (`running`, `waiting`, `needs_input` …). */
    val status: String? = null,
    /** Dim 1-line summary of the child's newest activity item. */
    @SerialName("latest_step") val latestStep: String? = null,
)

@Immutable
@Serializable
data class ChatBackgroundThread(
    @SerialName("thread_id") val threadId: String,
    val title: String,
    val state: String,
    val source: String,
    @SerialName("task_id") val taskId: String? = null,
    val project: String? = null,
    val provider: String? = null,
    val model: String? = null,
    @SerialName("latest_step") val latestStep: String? = null,
    @SerialName("needs_input_id") val needsInputId: String? = null,
    @SerialName("started_at") val startedAt: Double? = null,
    @SerialName("settled_at") val settledAt: Double? = null,
    @SerialName("updated_at") val updatedAt: Double? = null,
    val link: String? = null,
    @SerialName("can_stop") val canStop: Boolean = false,
    @SerialName("can_unwatch") val canUnwatch: Boolean = false,
) {
    val active: Boolean get() = state == "running" || state == "needs_input"
}

@Serializable
data class ChatMessagesResponse(
    val messages: List<ChatMessage> = emptyList(),
    val engine: String = ChatEngines.CLAUDE,
    val running: Boolean = false,
    @SerialName("busy_kind") val busyKind: String? = null,
    @SerialName("busy_reason") val busyReason: String? = null,
    @SerialName("busy_since") val busySince: Double? = null,
    @SerialName("background_tasks") val backgroundTasks: List<ChatBackgroundTask> = emptyList(),
    val threads: List<ChatBackgroundThread> = emptyList(),
    @SerialName("threads_rev") val threadsRev: Long = 0,
    @SerialName("browser_handoffs") val browserHandoffs: List<BrowserHandoffSession>? = null,
    val progress: ChatProgress? = null,
    val streaming: ChatMessage? = null,
    @SerialName("queued_ids") val queuedIds: List<String> = emptyList(),
    @SerialName("has_more") val hasMore: Boolean = false,
    val delta: Boolean = false,
    @SerialName("after_found") val afterFound: Boolean? = null,
    @SerialName("last_event_id") val lastEventId: Long? = null,
    val ts: Long = 0L,
    @SerialName("server_id") val serverId: String? = null,
    @SerialName("deleted_ids") val deletedIds: Set<String> = emptySet(),
    @SerialName("deleted_attachment_ids") val deletedAttachmentIds: Set<String> = emptySet(),
    /** Latest reactions of recently reacted messages, also ones older than a delta's cursor. */
    @SerialName("message_reactions") val messageReactions: Map<String, List<String>> = emptyMap(),
    @SerialName("t3_captains_enabled") val t3CaptainsEnabled: Boolean = false,
    @SerialName("user_status_update") val userStatusUpdate: String? = null,
)

@Serializable
data class ChatSendRequest(
    val text: String,
    @SerialName("client_id") val clientId: String,
    val attachments: List<ChatAttachment>? = null,
    @SerialName("job_attachments") val jobAttachments: List<ChatJobAttachment>? = null,
    @SerialName("reply_to_id") val replyToId: String? = null,
    val mode: String? = null,
)

@Serializable
data class ChatSendResponse(
    val ok: Boolean = true,
    val deduped: Boolean = false,
    @SerialName("user_message") val userMessage: ChatMessage,
    @SerialName("assistant_message") val assistantMessage: ChatMessage? = null,
    val engine: String = ChatEngines.CLAUDE,
    val running: Boolean = false,
)

@Serializable
data class ChatSteerRequest(
    @SerialName("message_id") val messageId: String,
)

@Serializable
data class ChatSteerResponse(
    val ok: Boolean = true,
    val status: String = "steered",
    val steered: Boolean = false,
    @SerialName("user_message") val userMessage: ChatMessage,
    val running: Boolean = false,
)

@Serializable
data class ChatSteerErrorBody(
    val error: String? = null,
    @SerialName("user_message") val userMessage: ChatMessage? = null,
    val running: Boolean? = null,
)

@Serializable
data class ChatDeleteQueuedRequest(
    val id: String,
    @SerialName("keep_attachments") val keepAttachments: Boolean = false,
)

@Serializable
data class ChatReactionRequest(
    val emoji: String,
    val active: Boolean,
)

@Serializable
data class ChatReactionResponse(
    val ok: Boolean = true,
    val id: String = "",
    val reactions: List<String> = emptyList(),
    val changed: Boolean = false,
)

@Serializable
data class ChatDeleteResponse(
    val ok: Boolean = true,
    val id: String = "",
    val deleted: Boolean = false,
    @SerialName("deleted_attachment_ids") val deletedAttachmentIds: Set<String> = emptySet(),
    @SerialName("queued_ids") val queuedIds: List<String> = emptyList(),
    val running: Boolean = false,
)

@Serializable
data class ChatNewResponse(
    val ok: Boolean = true,
    val engine: String = ChatEngines.CLAUDE,
    @SerialName("boundary_message") val boundaryMessage: ChatMessage,
    val running: Boolean = false,
)

@Serializable
data class ChatUploadRequest(
    val name: String,
    @SerialName("mime_type") val mimeType: String,
    @SerialName("data_base64") val dataBase64: String,
)

sealed interface ChatSseEvent {
    data class Snapshot(
        val engine: String,
        val running: Boolean,
        val progress: ChatProgress?,
        val queuedIds: List<String>,
        val ts: Long,
        val streaming: ChatMessage? = null,
        val lastEventId: Long? = null,
        val replayGap: Boolean = false,
        val busyKind: String? = null,
        val busyReason: String? = null,
        val busySince: Double? = null,
        val backgroundTasks: List<ChatBackgroundTask> = emptyList(),
        /** `null` when the server predates pending-input cards (keep current state). */
        val pendingInputs: List<PendingUserRequest>? = null,
        /** `null` when the server predates snapshot queuedRuns (keep current state). */
        val queuedRuns: List<QueuedRunItem>? = null,
        /** `null` when the server predates remote browser handoffs (keep current state). */
        val browserHandoffs: List<BrowserHandoffSession>? = null,
        val serverId: String? = null,
        val deletedIds: Set<String> = emptySet(),
        val deletedAttachmentIds: Set<String> = emptySet(),
        val messageReactions: Map<String, List<String>> = emptyMap(),
        val captainStatus: String? = null,
        val threads: List<ChatBackgroundThread> = emptyList(),
        val threadsRev: Long = 0,
    ) : ChatSseEvent

    @Serializable
    data class Threads(
        val threads: List<ChatBackgroundThread>,
        @SerialName("threads_rev") val threadsRev: Long,
        val ts: Long = 0,
        val eventId: Long? = null,
    ) : ChatSseEvent

    /** `browser_handoff`: live remote browser handoff created/updated/completed/cancelled/expired. */
    data class BrowserHandoff(
        val event: String,
        val session: BrowserHandoffSession?,
        val sessions: List<BrowserHandoffSession>,
        val ts: Long,
        val eventId: Long? = null,
    ) : ChatSseEvent

    /** `pending_inputs`: question / secret cards + live background agents changed. */
    data class PendingInputs(
        val inputs: List<PendingUserRequest>,
        val backgroundTasks: List<ChatBackgroundTask>,
        val ts: Long,
        val eventId: Long? = null,
    ) : ChatSseEvent

    /** `queue`: queued T3 runs changed (pushed over Chat SSE). */
    data class Queue(
        val items: List<QueuedRunItem>,
        val ts: Long,
        val eventId: Long? = null,
    ) : ChatSseEvent

    data class Message(
        val message: ChatMessage,
        val running: Boolean,
        val engine: String?,
        val progress: ChatProgress?,
        val hasProgressField: Boolean,
        val steered: Boolean?,
        val removedMessageId: String?,
        val ts: Long,
        val eventId: Long? = null,
    ) : ChatSseEvent

    data class Delta(
        val id: String,
        val replyTo: String?,
        val engine: String?,
        val text: String,
        val delta: String?,
        val createdAt: Double,
        val running: Boolean,
        val ts: Long,
        val htmlRenders: List<HtmlRenderPayload> = emptyList(),
        val eventId: Long? = null,
    ) : ChatSseEvent

    data class Progress(
        val running: Boolean,
        val progress: ChatProgress?,
        val ts: Long,
        val eventId: Long? = null,
    ) : ChatSseEvent

    data class MessageDeleted(
        val id: String,
        val ts: Long,
        val eventId: Long? = null,
        val deletedAttachmentIds: Set<String> = emptySet(),
    ) : ChatSseEvent

    /** `message_reaction`: the full reaction list of one message after a change. */
    data class MessageReaction(
        val id: String,
        val reactions: List<String>,
        val ts: Long,
        val eventId: Long? = null,
    ) : ChatSseEvent

    data class State(
        val running: Boolean,
        val engine: String?,
        val queuedIds: List<String>,
        val ts: Long,
        val busyKind: String? = null,
        val busyReason: String? = null,
        val busySince: Double? = null,
        val backgroundTasks: List<ChatBackgroundTask> = emptyList(),
        val eventId: Long? = null,
        val captainStatus: String? = null,
    ) : ChatSseEvent
}

@Immutable
@Serializable
data class LinkPreview(
    val url: String,
    val domain: String = "",
    val title: String? = null,
    val description: String? = null,
    val image: String? = null,
    @SerialName("site_name") val siteName: String? = null,
)

@Serializable
data class LinkPreviewResponse(
    val ok: Boolean = true,
    val preview: LinkPreview? = null,
)

@Serializable
data class ChatCacheState(
    val messages: List<ChatMessage> = emptyList(),
    val engine: String = ChatEngines.CLAUDE,
    @SerialName("has_more") val hasMore: Boolean = false,
    val deletedIds: Set<String> = emptySet(),
)

/**
 * Short-TTL disk cache for non-secret pending question/secret *request prompts* (never secret values)
 * so cold-start taps on a pending-input push notification hydrate the interactive card at frame 0.
 */
@Serializable
data class ChatPendingInputsCache(
    val pendingInputs: List<JsonObject> = emptyList(),
    val backgroundTasks: List<ChatBackgroundTask> = emptyList(),
)

/**
 * Structured metadata extracted from a `cat="chat"` FCM data-only push payload.
 * Backwards-compatible with older servers that only send `id`, `title`, and `body`.
 */
data class ChatPushPayload(
    val pushId: String,
    val title: String,
    val body: String,
    val event: String? = null, // "message" | "pending_input"
    val messageId: String? = null,
    val role: String? = null,
    val engine: String? = null,
    val status: String? = null,
    val createdAt: Double? = null,
    val replyTo: String? = null,
    val running: Boolean? = null,
    val hasAttachments: Boolean = false,
    val error: String? = null,
    val text: String? = null,
    val textTruncated: Boolean = false,
    val pendingKind: String? = null,
    val requestId: String? = null,
    val threadId: String? = null,
) {
    val isPendingInput: Boolean
        get() = event.equals("pending_input", ignoreCase = true)

    val isOtaTrigger: Boolean
        get() = pushId.startsWith("ota-trigger-")

    /**
     * Converts structured message metadata into a temporary [ChatMessage] (`pushSeeded = true`)
     * carrying the authoritative server message ID so frame-0 rendering is instant even before
     * the background HTTP sync finishes, and the subsequent sync reconciles in-place with zero
     * duplicate bubbles or ID mismatch.
     */
    fun toSeedMessage(fallbackCreatedAtSec: Double): ChatMessage? {
        if (isPendingInput || isOtaTrigger) return null
        val msgId = messageId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val resolvedRole = when (role?.trim()?.lowercase()) {
            ChatRoles.USER -> ChatRoles.USER
            ChatRoles.SYSTEM -> ChatRoles.SYSTEM
            else -> ChatRoles.ASSISTANT
        }
        val resolvedStatus = when (status?.trim()?.lowercase()) {
            ChatStatuses.ERROR -> ChatStatuses.ERROR
            ChatStatuses.PENDING -> ChatStatuses.PENDING
            ChatStatuses.STREAMING -> ChatStatuses.STREAMING
            else -> ChatStatuses.DONE
        }
        val resolvedError = if (resolvedStatus == ChatStatuses.ERROR) {
            error?.trim()?.takeIf { it.isNotEmpty() } ?: body.trim().takeIf { it.isNotEmpty() }
        } else {
            null
        }
        val resolvedText = if (resolvedStatus == ChatStatuses.ERROR) {
            text.orEmpty()
        } else {
            when {
                text != null -> text
                !hasAttachments -> body
                else -> ""
            }
        }
        if (resolvedStatus != ChatStatuses.ERROR && resolvedText.isBlank()) {
            // Attachment-only message without text: skip seeding a blank bubble and let background sync hydrate it.
            return null
        }
        if (resolvedStatus == ChatStatuses.ERROR && resolvedError.isNullOrBlank()) {
            return null
        }
        val resolvedCreatedAt = createdAt?.takeIf { it > 0.0 && !it.isNaN() && !it.isInfinite() }
            ?: fallbackCreatedAtSec
        return ChatMessage(
            id = msgId,
            role = resolvedRole,
            engine = ChatEngines.normalize(engine),
            text = resolvedText,
            createdAt = resolvedCreatedAt,
            status = resolvedStatus,
            error = resolvedError,
            replyTo = replyTo?.trim()?.takeIf { it.isNotEmpty() }?.let { JsonPrimitive(it) },
            optimistic = false,
            pushSeeded = true,
        )
    }

    companion object {
        fun fromFcmData(data: Map<String, String>): ChatPushPayload {
            val id = data["id"].orEmpty()
            val title = data["title"].orEmpty()
            val body = data["body"].orEmpty()
            val runningRaw = data["chat_running"]?.trim()?.lowercase()
            val running = when (runningRaw) {
                "1", "true" -> true
                "0", "false" -> false
                else -> null
            }
            val hasAttsRaw = data["chat_has_attachments"]?.trim()?.lowercase()
            val truncatedRaw = data["chat_text_truncated"]?.trim()?.lowercase()
            return ChatPushPayload(
                pushId = id,
                title = title,
                body = body,
                event = data["chat_event"]?.trim()?.takeIf { it.isNotEmpty() },
                messageId = data["chat_msg_id"]?.trim()?.takeIf { it.isNotEmpty() },
                role = data["chat_role"]?.trim()?.takeIf { it.isNotEmpty() },
                engine = data["chat_engine"]?.trim()?.takeIf { it.isNotEmpty() },
                status = data["chat_status"]?.trim()?.takeIf { it.isNotEmpty() },
                createdAt = data["chat_created_at"]?.trim()?.toDoubleOrNull()?.takeIf { it > 0.0 },
                replyTo = data["chat_reply_to"]?.trim()?.takeIf { it.isNotEmpty() },
                running = running,
                hasAttachments = hasAttsRaw == "1" || hasAttsRaw == "true",
                error = data["chat_error"]?.trim()?.takeIf { it.isNotEmpty() },
                text = data["chat_text"],
                textTruncated = truncatedRaw == "1" || truncatedRaw == "true",
                pendingKind = data["chat_pending_kind"]?.trim()?.takeIf { it.isNotEmpty() },
                requestId = data["chat_request_id"]?.trim()?.takeIf { it.isNotEmpty() },
                threadId = data["chat_thread_id"]?.trim()?.takeIf { it.isNotEmpty() },
            )
        }
    }
}

/**
 * Process-wide live chat sync events emitted by [ChatRepository] during FCM background pre-sync
 * or inline notification replies so any live [ChatViewModel] updates immediately while backgrounded.
 */
sealed interface ChatBackgroundSyncEvent {
    val syncedAtMs: Long

    data class PushSeed(
        val message: ChatMessage,
        val running: Boolean?,
        override val syncedAtMs: Long,
    ) : ChatBackgroundSyncEvent

    data class AuthoritativeSync(
        val response: ChatMessagesResponse,
        val pendingInputs: PendingInputsSnapshot? = null,
        override val syncedAtMs: Long,
    ) : ChatBackgroundSyncEvent

    data class PendingInputsSync(
        val pendingInputs: PendingInputsSnapshot,
        override val syncedAtMs: Long,
    ) : ChatBackgroundSyncEvent
}

/**
 * Latest in-memory background sync snapshot kept in [ChatRepository] so a [ChatViewModel]
 * created right after an FCM wakeup hydrates `running`, `busyKind`, `activeProgress`,
 * `backgroundTasks`, and `pendingInputs` synchronously on frame 0.
 */
data class ChatBackgroundSyncSnapshot(
    val engine: String,
    val running: Boolean,
    val busyKind: String? = null,
    val busyReason: String? = null,
    val busySince: Double? = null,
    val backgroundTasks: List<ChatBackgroundTask> = emptyList(),
    val activeProgress: ChatProgress? = null,
    val queuedIds: Set<String> = emptySet(),
    val pendingInputs: List<PendingUserRequest>? = null,
    val syncedAtMs: Long = System.currentTimeMillis(),
)

@Immutable
@Serializable
data class AgentModelOption(
    val id: String,
    val label: String,
    val efforts: List<String>? = null,
    @SerialName("supports_fast_mode") val supportsFastMode: Boolean = false,
)

@Immutable
@Serializable
data class GeminiInstanceOption(
    val id: String,
    val label: String,
    @SerialName("signed_in") val signedIn: Boolean = false,
    val email: String? = null,
)

@Immutable
@Serializable
data class KiroInstanceOption(
    val id: String,
    val label: String,
    @SerialName("signed_in") val signedIn: Boolean = false,
    val email: String? = null,
)

@Immutable
@Serializable
data class CodexInstanceOption(
    val id: String,
    val label: String,
    @SerialName("signed_in") val signedIn: Boolean = false,
    val email: String? = null,
)

@Immutable
@Serializable
data class ClaudeAgentConfig(
    val account: String? = null,
    val model: String = "",
    val effort: String = "",
    val models: List<AgentModelOption> = emptyList(),
    val efforts: List<String> = emptyList(),
)

@Immutable
@Serializable
data class GeminiAgentConfig(
    @SerialName("instance_id") val instanceId: String = "antigravity",
    val model: String = "",
    @SerialName("thought_level") val thoughtLevel: String = "",
    @SerialName("auto_rotate") val autoRotate: Boolean = false,
    val instances: List<GeminiInstanceOption> = emptyList(),
    val models: List<AgentModelOption> = emptyList(),
    val efforts: List<String> = emptyList(),
)

@Immutable
@Serializable
data class KiroAgentConfig(
    @SerialName("instance_id") val instanceId: String = "kiro",
    val model: String = "default",
    @SerialName("reasoning_effort") val reasoningEffort: String = "medium",
    val mode: String = "vibe",
    val instances: List<KiroInstanceOption> = emptyList(),
    val models: List<AgentModelOption> = emptyList(),
    val efforts: List<String> = emptyList(),
    val modes: List<String> = emptyList(),
)

@Immutable
@Serializable
data class CodexAgentConfig(
    @SerialName("instance_id") val instanceId: String = "codex",
    val model: String = "gpt-6.3-astra",
    @SerialName("reasoning_effort") val reasoningEffort: String = "medium",
    @SerialName("fast_mode") val fastMode: Boolean = false,
    @SerialName("service_tier") val serviceTier: String = "default",
    val instances: List<CodexInstanceOption> = emptyList(),
    val models: List<AgentModelOption> = emptyList(),
    val efforts: List<String> = emptyList(),
    @SerialName("service_tiers") val serviceTiers: List<String> = emptyList(),
)

@Immutable
@Serializable
data class ChatAgentSettings(
    val claude: ClaudeAgentConfig = ClaudeAgentConfig(),
    val gemini: GeminiAgentConfig = GeminiAgentConfig(),
    val kiro: KiroAgentConfig = KiroAgentConfig(),
    val codex: CodexAgentConfig = CodexAgentConfig(),
)

@Serializable
data class ClaudeSettingsPatch(
    val model: String? = null,
    val effort: String? = null,
)

@Serializable
data class GeminiSettingsPatch(
    @SerialName("instance_id") val instanceId: String? = null,
    val model: String? = null,
    @SerialName("thought_level") val thoughtLevel: String? = null,
)

@Serializable
data class KiroSettingsPatch(
    @SerialName("instance_id") val instanceId: String? = null,
    val model: String? = null,
    @SerialName("reasoning_effort") val reasoningEffort: String? = null,
    val mode: String? = null,
)

@Serializable
data class CodexSettingsPatch(
    @SerialName("instance_id") val instanceId: String? = null,
    val model: String? = null,
    @SerialName("reasoning_effort") val reasoningEffort: String? = null,
    @SerialName("fast_mode") val fastMode: Boolean? = null,
    @SerialName("service_tier") val serviceTier: String? = null,
)

@Serializable
data class ChatAgentSettingsPatch(
    val claude: ClaudeSettingsPatch? = null,
    val gemini: GeminiSettingsPatch? = null,
    val kiro: KiroSettingsPatch? = null,
    val codex: CodexSettingsPatch? = null,
) {
    val isEmpty: Boolean get() = claude == null && gemini == null && kiro == null && codex == null
}

@Serializable
data class ChatAgentSwitchRequest(
    val engine: String,
)

@Serializable
data class ChatAgentState(
    val engine: String = ChatEngines.CLAUDE,
    @SerialName("claude_active") val claudeActive: Boolean = false,
    @SerialName("gemini_active") val geminiActive: Boolean = false,
    @SerialName("kiro_active") val kiroActive: Boolean = false,
    @SerialName("codex_active") val codexActive: Boolean = false,
    val available: Boolean = true,
    val switching: Boolean = false,
)

data class AgentSelectionResult(
    val engine: String,
    val patch: ChatAgentSettingsPatch,
)

@Immutable
data class PreviewImageItem(
    val url: String,
    val name: String,
    val mimeType: String? = null,
    val linkUrl: String? = null,
)

@Immutable
data class EditingMessageState(
    val messageId: String,
    val previewText: String,
    val previousDraft: String,
    val previousAttachments: List<ChatAttachment>,
    val previousJobAttachments: List<ChatJobAttachment> = emptyList(),
)

class PickedLocalFile(
    val name: String,
    val mimeType: String,
    val bytes: ByteArray,
)

@Immutable
@Serializable
data class T3ThreadPeekMessage(
    val id: String = "",
    val role: String = ChatRoles.ASSISTANT,
    val text: String = "",
    val createdAt: Double = 0.0,
)

@Immutable
@Serializable
data class T3ThreadPeekResponse(
    val ok: Boolean = true,
    val threadId: String = "",
    val title: String = "",
    val status: String = "idle", // "working" | "completed" | "failed" | "idle"
    val rawStatus: String = "",
    val model: String? = null,
    val provider: String? = null,
    val elapsedMs: Long? = null,
    val runCount: Int = 0,
    val lastAssistantMessage: String = "",
    val messages: List<T3ThreadPeekMessage> = emptyList(),
    val ts: Long = 0L,
)

@Immutable
data class QuotedCitation(
    val id: String,
    val messageId: String,
    val senderLabel: String,
    val excerpt: String,
)

// ---------------------------------------------------------------- Wave 2: Pending Requests & Secrets

@Serializable
data class PendingRequestsResponse(
    val ok: Boolean = true,
    val threadId: String? = null,
    val engine: String? = null,
    val requests: List<JsonObject> = emptyList(),
    val ts: Long = 0L,
)

@Serializable
data class PendingRequestRespondBody(
    val requestId: String,
    val answers: JsonObject,
    val threadId: String? = null,
    val engine: String? = null,
)

@Serializable
data class PendingRequestRespondResponse(
    val ok: Boolean = true,
    val threadId: String? = null,
    val engine: String? = null,
    val requestId: String = "",
    val result: JsonObject = JsonObject(emptyMap()),
    val ts: Long = 0L,
)

enum class PendingRequestKind {
    QUESTION,
    SECRET,
}

@Immutable
data class PendingQuestionOption(
    val label: String,
    val value: String,
    val description: String? = null,
)

@Immutable
data class PendingQuestion(
    val key: String,
    val header: String? = null,
    val question: String,
    val multiSelect: Boolean = false,
    val options: List<PendingQuestionOption> = emptyList(),
    val allowCustomAnswer: Boolean = true,
)

@Immutable
data class PendingSecretField(
    val name: String,
    val label: String,
    val placeholder: String? = null,
    val isSecret: Boolean = true,
    val optional: Boolean = false,
)

@Immutable
data class PendingUserRequest(
    val requestId: String,
    val threadId: String? = null,
    val kind: PendingRequestKind = PendingRequestKind.QUESTION,
    val title: String? = null,
    val reason: String? = null,
    val questions: List<PendingQuestion> = emptyList(),
    val secretFields: List<PendingSecretField> = emptyList(),
    /** Sign-in / setup page the agent attached to a secret request. */
    val url: String? = null,
    /** True when the request comes from a delegated background agent, not the main thread. */
    val isChild: Boolean = false,
    val threadTitle: String? = null,
) {
    /** Stable UI key across threads (`requestId` alone is only unique within one thread). */
    val key: String get() = "${kind.name}:${threadId.orEmpty()}:$requestId"
}

@Serializable
data class PendingInputsResponse(
    val ok: Boolean = true,
    val threadId: String? = null,
    val engine: String? = null,
    val pendingInputs: List<JsonObject> = emptyList(),
    val backgroundTasks: List<ChatBackgroundTask> = emptyList(),
    val ts: Long = 0L,
)

data class PendingInputsSnapshot(
    val inputs: List<PendingUserRequest>,
    val backgroundTasks: List<ChatBackgroundTask>,
)

/**
 * Parser for `/pc/api/chat/pending-input` cards (`kind` = `question` | `secret`), shared by the
 * REST poll, the SSE `pending_inputs` event, and the SSE `snapshot.pendingInputs` field.
 */
object PendingInputParser {
    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

    private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull

    fun parse(raw: JsonObject): PendingUserRequest? {
        val rid = raw.str("requestId") ?: return null
        val tid = raw.str("threadId") ?: return null
        val isChild = raw.bool("isChild") ?: false
        val threadTitle = raw.str("threadTitle")
        return when (raw.str("kind")) {
            "question" -> {
                val qs = (raw["questions"] as? JsonArray).orEmpty().mapIndexedNotNull { idx, el ->
                    val q = el as? JsonObject ?: return@mapIndexedNotNull null
                    val text = q.str("question") ?: return@mapIndexedNotNull null
                    val opts = (q["options"] as? JsonArray).orEmpty().mapNotNull { o ->
                        val obj = o as? JsonObject ?: return@mapNotNull null
                        val label = obj.str("label") ?: return@mapNotNull null
                        PendingQuestionOption(
                            label = label,
                            value = obj.str("value") ?: label,
                            description = obj.str("description"),
                        )
                    }
                    PendingQuestion(
                        key = q.str("id") ?: idx.toString(),
                        header = q.str("header"),
                        question = text,
                        multiSelect = q.bool("multiSelect") ?: false,
                        options = opts,
                        allowCustomAnswer = q.bool("allowCustomAnswer") ?: true,
                    )
                }
                if (qs.isEmpty()) {
                    null
                } else {
                    PendingUserRequest(
                        requestId = rid,
                        threadId = tid,
                        kind = PendingRequestKind.QUESTION,
                        title = if (isChild) threadTitle else null,
                        questions = qs,
                        isChild = isChild,
                        threadTitle = threadTitle,
                    )
                }
            }
            "secret" -> {
                val label = raw.str("label") ?: "Secret"
                val fields = (raw["fields"] as? JsonArray).orEmpty().mapNotNull { el ->
                    val f = el as? JsonObject ?: return@mapNotNull null
                    val name = f.str("name") ?: return@mapNotNull null
                    PendingSecretField(
                        name = name,
                        label = f.str("label") ?: name,
                        placeholder = f.str("placeholder"),
                        isSecret = f.bool("secret") ?: true,
                        optional = f.bool("optional") ?: false,
                    )
                }
                PendingUserRequest(
                    requestId = rid,
                    threadId = tid,
                    kind = PendingRequestKind.SECRET,
                    title = label,
                    reason = raw.str("reason"),
                    // Empty list = single-secret mode; the card renders one masked field.
                    secretFields = fields,
                    url = raw.str("url")?.takeIf { it.startsWith("https://") || it.startsWith("http://") },
                    isChild = isChild,
                    threadTitle = threadTitle,
                ).let { req ->
                    if (fields.isEmpty()) {
                        req.copy(
                            secretFields = listOf(
                                PendingSecretField(
                                    name = SINGLE_SECRET_FIELD,
                                    label = label,
                                    placeholder = raw.str("placeholder"),
                                    isSecret = true,
                                ),
                            ),
                        )
                    } else {
                        req
                    }
                }
            }
            else -> null
        }
    }

    fun parseAll(arr: List<JsonObject>): List<PendingUserRequest> =
        arr.mapNotNull { runCatching { parse(it) }.getOrNull() }.distinctBy { it.key }

    /** Field name the card uses for single-secret mode (sent to the server as `secret`). */
    const val SINGLE_SECRET_FIELD = "__secret__"

    /** Secrets first (they block a tool call), then questions; drop locally dismissed cards. */
    fun visible(inputs: List<PendingUserRequest>, dismissed: Set<String>): List<PendingUserRequest> =
        inputs.filter { it.key !in dismissed }
            .sortedBy { if (it.kind == PendingRequestKind.SECRET) 0 else 1 }

    /** Build the `/pending-input/answer` question payload: single → string, multi → list. */
    fun questionAnswers(
        questions: List<PendingQuestion>,
        selections: Map<String, Set<String>>,
        customText: Map<String, String>,
    ): JsonObject = buildJsonObject {
        for (q in questions) {
            val picked = q.options.filter { it.value in selections[q.key].orEmpty() }.map { it.value }.toMutableList()
            val custom = customText[q.key]?.trim().orEmpty()
            if (custom.isNotEmpty()) picked.add(custom)
            val distinct = picked.distinct()
            if (distinct.isEmpty()) continue
            if (q.multiSelect) {
                put(q.key, JsonArray(distinct.map { JsonPrimitive(it) }))
            } else {
                put(q.key, distinct.last())
            }
        }
    }

    /** Body for a secret answer. Values are only ever placed in this request body. */
    fun secretAnswerBody(request: PendingUserRequest, values: Map<String, String>?): JsonObject = buildJsonObject {
        put("kind", "secret")
        put("threadId", request.threadId.orEmpty())
        put("requestId", request.requestId)
        if (values == null) {
            put("action", "decline")
            return@buildJsonObject
        }
        put("action", "save")
        val single = request.secretFields.singleOrNull()?.takeIf { it.name == SINGLE_SECRET_FIELD }
        if (single != null) {
            put("secret", values[SINGLE_SECRET_FIELD].orEmpty())
        } else {
            put(
                "values",
                buildJsonObject {
                    for (f in request.secretFields) {
                        val v = values[f.name].orEmpty()
                        if (v.isNotEmpty()) put(f.name, v)
                    }
                },
            )
        }
    }

    /** Required fields filled (optional fields may stay empty). */
    fun canSave(fields: List<PendingSecretField>, values: Map<String, String>): Boolean =
        fields.isNotEmpty() && fields.all { it.optional || !values[it.name].isNullOrEmpty() }
}

/**
 * Pure rules for the composer-integrated question panel: the composer text box doubles as the
 * custom ("Other") answer for the active question, and Send advances / submits.
 */
object QuestionComposerLogic {

    sealed interface SendResult {
        /** Nothing to send (no selection and no usable typed text). */
        data object None : SendResult

        /** Move to [index]; [customText] carries the typed answer stored for the left question. */
        data class Advance(val index: Int, val customText: Map<String, String>) : SendResult

        data class Submit(val answers: JsonObject) : SendResult
    }

    /** Hide descriptions that are empty or merely repeat the label. */
    fun showDescription(option: PendingQuestionOption): Boolean {
        val desc = option.description
        return !desc.isNullOrBlank() && !desc.trim().equals(option.label.trim(), ignoreCase = true)
    }

    /** Typed composer text counts as an answer only when the question accepts free text. */
    fun acceptsTypedAnswer(question: PendingQuestion): Boolean =
        question.allowCustomAnswer || question.options.isEmpty()

    fun isAnswered(question: PendingQuestion, selections: Map<String, Set<String>>, customText: Map<String, String>): Boolean {
        val picked = selections[question.key].orEmpty().any { v -> question.options.any { it.value == v } }
        val typed = acceptsTypedAnswer(question) && customText[question.key]?.isNotBlank() == true
        return picked || typed
    }

    /**
     * Whether the composer Send button should answer the current question right now. Takes a
     * boolean (not the text) so keystrokes don't recompose the composer chrome.
     */
    fun canSend(
        question: PendingQuestion?,
        selections: Map<String, Set<String>>,
        hasTypedText: Boolean,
    ): Boolean {
        question ?: return false
        return isAnswered(question, selections, if (hasTypedText) mapOf(question.key to "x") else emptyMap())
    }

    /**
     * Send from the composer. [typed] is the composer text for the question at [index]. On the
     * last question (or a single question) every question must be answered, otherwise we jump to
     * the first unanswered one.
     */
    fun onSend(
        questions: List<PendingQuestion>,
        index: Int,
        selections: Map<String, Set<String>>,
        customText: Map<String, String>,
        typed: String,
    ): SendResult {
        val current = questions.getOrNull(index) ?: return SendResult.None
        val custom = customText.toMutableMap()
        val trimmed = typed.trim()
        if (trimmed.isNotEmpty() && acceptsTypedAnswer(current)) custom[current.key] = trimmed else custom.remove(current.key)
        if (!isAnswered(current, selections, custom)) return SendResult.None
        if (index < questions.lastIndex) return SendResult.Advance(index + 1, custom)
        val firstUnanswered = questions.indexOfFirst { !isAnswered(it, selections, custom) }
        if (firstUnanswered >= 0) return SendResult.Advance(firstUnanswered, custom)
        val answers = PendingInputParser.questionAnswers(
            questions = questions,
            selections = selections,
            customText = questions.associate { q ->
                q.key to if (acceptsTypedAnswer(q)) custom[q.key].orEmpty() else ""
            },
        )
        return if (answers.isEmpty()) SendResult.None else SendResult.Submit(answers)
    }

    /** Composer placeholder: question mode replaces the normal Steer/Queue/Message copy. */
    /** [engineLabel] is null in a member's chat, which never names a model. */
    fun placeholder(
        activeQuestion: PendingQuestion?,
        engineLabel: String?,
        canSteerOrQueue: Boolean,
        busySendMode: ChatBusySendMode,
    ): String = when {
        activeQuestion != null && activeQuestion.options.isEmpty() -> "Type your answer…"
        activeQuestion != null && acceptsTypedAnswer(activeQuestion) -> "Or type another answer…"
        activeQuestion != null -> "Pick an option above…"
        engineLabel == null -> when {
            !canSteerOrQueue -> "Message…"
            busySendMode == ChatBusySendMode.STEER -> "Steer…"
            else -> "Queue a follow-up…"
        }
        canSteerOrQueue && busySendMode == ChatBusySendMode.STEER -> "Steer $engineLabel…"
        canSteerOrQueue -> "Queue follow-up for $engineLabel…"
        else -> "Message $engineLabel"
    }
}

object PendingRequestParser {
    private fun JsonObject.str(vararg keys: String): String? {
        for (k in keys) {
            val v = (this[k] as? JsonPrimitive)?.contentOrNull?.trim()
            if (!v.isNullOrEmpty()) return v
        }
        return null
    }

    private fun JsonObject.bool(vararg keys: String): Boolean? {
        for (k in keys) {
            val v = (this[k] as? JsonPrimitive)?.booleanOrNull
            if (v != null) return v
        }
        return null
    }

    fun parse(raw: JsonObject, fallbackThreadId: String? = null): PendingUserRequest? {
        val rid = raw.str("requestId", "request_id", "id") ?: return null
        val tid = raw.str("threadId", "thread_id") ?: fallbackThreadId
        val rawKind = raw.str("kind", "type", "requestType")?.lowercase() ?: ""
        val isSecretExplicit = rawKind.contains("secret") ||
            raw.bool("isSecret", "secret", "masked") == true ||
            raw["fields"] is JsonArray ||
            (raw.str("label") != null && raw["questions"] == null)

        val title = raw.str("title", "label", "header")
        val reason = raw.str("reason", "description", "subtitle")

        if (isSecretExplicit) {
            val fields = parseSecretFields(raw, fallbackLabel = title ?: "Secret value")
            return PendingUserRequest(
                requestId = rid,
                threadId = tid,
                kind = PendingRequestKind.SECRET,
                title = title ?: "Private secret input",
                reason = reason,
                secretFields = fields,
            )
        }

        val rawQuestions = (raw["questions"] as? JsonArray).orEmpty()
        val parsedQuestions = rawQuestions.mapIndexedNotNull { idx, elem ->
            val qObj = elem as? JsonObject ?: return@mapIndexedNotNull null
            val qText = qObj.str("question", "prompt", "text", "label") ?: return@mapIndexedNotNull null
            val qKey = qObj.str("id", "key", "name") ?: idx.toString()
            val qHeader = qObj.str("header", "title")
            val multi = qObj.bool("multiSelect", "is_multi_select", "isMultiSelect", "multiple") ?: false
            val opts = parseOptions(qObj["options"] as? JsonArray)
            PendingQuestion(
                key = qKey,
                header = qHeader,
                question = qText,
                multiSelect = multi,
                options = opts,
            )
        }

        // If a single-question prompt looks explicitly like a secret request with no options
        if (parsedQuestions.size == 1 && parsedQuestions[0].options.isEmpty() && isLikelySecretPromptText(parsedQuestions[0].question)) {
            return PendingUserRequest(
                requestId = rid,
                threadId = tid,
                kind = PendingRequestKind.SECRET,
                title = parsedQuestions[0].header ?: title ?: "Private secret input",
                reason = parsedQuestions[0].question,
                secretFields = listOf(
                    PendingSecretField(
                        name = parsedQuestions[0].key,
                        label = parsedQuestions[0].header ?: "Secret",
                        placeholder = "Enter value securely",
                        isSecret = true,
                    ),
                ),
            )
        }

        val effectiveQuestions = if (parsedQuestions.isNotEmpty()) {
            parsedQuestions
        } else {
            val singlePrompt = raw.str("question", "prompt", "text", "message")
            if (singlePrompt != null) {
                listOf(
                    PendingQuestion(
                        key = "0",
                        header = title,
                        question = singlePrompt,
                        multiSelect = raw.bool("multiSelect", "is_multi_select") ?: false,
                        options = parseOptions(raw["options"] as? JsonArray),
                    ),
                )
            } else {
                emptyList()
            }
        }

        if (effectiveQuestions.isEmpty()) return null
        return PendingUserRequest(
            requestId = rid,
            threadId = tid,
            kind = PendingRequestKind.QUESTION,
            title = title,
            reason = reason,
            questions = effectiveQuestions,
        )
    }

    private fun parseOptions(arr: JsonArray?): List<PendingQuestionOption> {
        if (arr == null) return emptyList()
        return arr.mapNotNull { el ->
            when (el) {
                is JsonPrimitive -> {
                    val s = el.contentOrNull?.trim()
                    if (s.isNullOrEmpty()) null else PendingQuestionOption(label = s, value = s)
                }
                is JsonObject -> {
                    val label = el.str("label", "title", "text", "value") ?: return@mapNotNull null
                    val value = el.str("value", "id", "label") ?: label
                    val desc = el.str("description", "subtitle", "detail")
                    PendingQuestionOption(label = label, value = value, description = desc)
                }
                else -> null
            }
        }
    }

    private fun parseSecretFields(raw: JsonObject, fallbackLabel: String): List<PendingSecretField> {
        val rawFields = raw["fields"] as? JsonArray
        val parsed = rawFields?.mapIndexedNotNull { idx, el ->
            val obj = el as? JsonObject ?: return@mapIndexedNotNull null
            val name = obj.str("name", "id", "key") ?: idx.toString()
            val label = obj.str("label", "title", "name") ?: "Field ${idx + 1}"
            val placeholder = obj.str("placeholder")
            val isSec = obj.bool("secret", "isSecret", "masked") ?: true
            PendingSecretField(name = name, label = label, placeholder = placeholder, isSecret = isSec)
        }.orEmpty()
        if (parsed.isNotEmpty()) return parsed
        return listOf(
            PendingSecretField(
                name = "value",
                label = fallbackLabel,
                placeholder = raw.str("placeholder") ?: "Enter secret value",
                isSecret = true,
            ),
        )
    }

    private val SECRET_REQUEST_PROMPT_REGEX = Regex(
        """(?i)(?:\b(?:enter|provide|paste|type|supply|input|share)\b.{0,40}\b(?:password|passphrase|api[\s_-]?key|access[\s_-]?token|auth[\s_-]?token|bearer[\s_-]?token|secret[\s_-]?key|client[\s_-]?secret|sudo\s+password|pin\b|pairing\s+code)\b|\[secret-request\]|request_secret)""",
    )

    fun isLikelySecretPromptText(text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty() || clean.length > 1200) return false
        return SECRET_REQUEST_PROMPT_REGEX.containsMatchIn(clean)
    }
}

// ---------------------------------------------------------------- Wave 2: T3 Queued Runs

@Serializable
data class ChatQueueResponse(
    val ok: Boolean = true,
    val threadId: String? = null,
    val engine: String? = null,
    val items: List<JsonObject> = emptyList(),
    val ts: Long = 0L,
)

@Serializable
data class ChatQueueActionRequest(
    val action: String, // "edit" | "cancel" | "promote_to_steer"
    val queuedRunId: String,
    val text: String? = null,
    val targetRunId: String? = null,
    val threadId: String? = null,
    val engine: String? = null,
)

@Serializable
data class ChatQueueActionResponse(
    val ok: Boolean = true,
    val action: String = "",
    val status: String? = null,
    val threadId: String? = null,
    val engine: String? = null,
    val queuedRunId: String = "",
    @SerialName("user_message") val userMessage: ChatMessage? = null,
    val running: Boolean? = null,
    val result: JsonObject = JsonObject(emptyMap()),
    val ts: Long = 0L,
)

enum class QueuedRunSource {
    T3_QUEUE,
    LOCAL_CHAT_QUEUE,
}

@Immutable
data class QueuedRunItem(
    val id: String,
    val text: String,
    val createdAt: Double? = null,
    val attachmentCount: Int = 0,
    val jobAttachments: List<ChatJobAttachment> = emptyList(),
    val source: QueuedRunSource = QueuedRunSource.T3_QUEUE,
    val localMessage: ChatMessage? = null,
)

object QueuedRunParser {
    fun parse(raw: JsonObject): QueuedRunItem? {
        val id = listOf("queuedRunId", "queued_run_id", "runId", "id")
            .firstNotNullOfOrNull { k -> (raw[k] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } }
            ?: return null
        val text = listOf("text", "message", "prompt", "preview", "summary")
            .firstNotNullOfOrNull { k -> (raw[k] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } }
            ?: ""
        val createdAt = listOf("createdAt", "created_at", "ts")
            .firstNotNullOfOrNull { k -> (raw[k] as? JsonPrimitive)?.doubleOrNull }
        val attCount = (raw["attachmentCount"] as? JsonPrimitive)?.intOrNull
            ?: (raw["attachments"] as? JsonArray)?.size
            ?: 0
        return QueuedRunItem(
            id = id,
            text = text,
            createdAt = createdAt,
            attachmentCount = attCount,
            source = QueuedRunSource.T3_QUEUE,
        )
    }
}

// ---------------------------------------------------------------- Wave 2: Draft Stash

@Immutable
@Serializable
data class StashedDraft(
    val id: String,
    val text: String,
    val createdAtMs: Long,
)

// ---------------------------------------------------------------- Wave 2: Inline Quota & Instance Switch

@Immutable
data class SuggestedInstanceSwitch(
    val targetEngine: String,
    val targetInstanceId: String?,
    val targetLabel: String,
    val targetRemainingPct: Int?,
)

@Immutable
data class ActiveQuotaStatus(
    val activeLabel: String,
    val usedPct: Int,
    val remainingPct: Int,
    val windowShortLabel: String, // "5h", "wk", or "mo"
    val resetsIn: String? = null,
    val isNearLimit: Boolean = false, // >= 90% used
    val isAtLimit: Boolean = false, // >= 98% used
    val suggestedSwitch: SuggestedInstanceSwitch? = null,
)

@Serializable
internal data class ChatErrorPayload(
    val error: String? = null,
)
