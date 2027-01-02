package com.neekhar.pccontrol.feature.chat

import androidx.compose.runtime.Immutable
import com.neekhar.pccontrol.core.platform.MarkdownStripper
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

const val THINKING_INDICATOR_ID = "__chat_thinking__"
const val MAX_ATTACHMENTS = 4
const val MAX_JOB_ATTACHMENTS = 4
const val MAX_ATTACHMENT_BYTES = 15 * 1024 * 1024
const val INLINE_IMAGE_MAX_HEIGHT_DP = 440
const val INLINE_IMAGE_MIN_WIDTH_DP = 64
const val INLINE_IMAGE_MIN_HEIGHT_DP = 48
const val INLINE_IMAGE_DEFAULT_ASPECT = 4.0 / 3.0

const val SWIPE_REPLY_ACTIVATION_DX = 10f
const val SWIPE_REPLY_DIRECTION_RATIO = 1.5f
const val SWIPE_REPLY_THRESHOLD = 60f
const val SWIPE_REPLY_RESET_THRESHOLD = 48f
const val SWIPE_REPLY_MAX_DRAG = 84f

data class ChatTarget(
    val baseUrl: String,
    val headers: Map<String, String>,
    val custom: Boolean,
)

@Immutable
data class ChatAttachmentSource(
    val uri: String,
    val headers: Map<String, String> = emptyMap(),
)

data class ChatSseParseResult(
    val events: List<ChatSseEvent>,
    val rest: String,
    val lastEventId: String? = null,
)

enum class TableAlignment {
    LEFT,
    CENTER,
    RIGHT,
}

@Immutable
sealed interface MessageSegment {
    @Immutable
    data class Text(val text: String) : MessageSegment

    @Immutable
    data class CodeBlock(val lang: String, val code: String) : MessageSegment

    @Immutable
    data class Table(
        val headers: List<String>,
        val alignments: List<TableAlignment>,
        val rows: List<List<String>>,
    ) : MessageSegment

    @Immutable
    data class Image(
        val alt: String,
        val url: String,
        val linkUrl: String? = null,
    ) : MessageSegment

    @Immutable
    data class Details(
        val summary: String,
        val body: String,
        val initiallyOpen: Boolean = false,
    ) : MessageSegment
}

@Immutable
sealed interface InlineToken {
    @Immutable
    data class Text(val text: String) : InlineToken

    @Immutable
    data class Code(val code: String) : InlineToken

    @Immutable
    data class Bold(val children: List<InlineToken>) : InlineToken

    @Immutable
    data class Italic(val children: List<InlineToken>) : InlineToken

    @Immutable
    data class Strike(val children: List<InlineToken>) : InlineToken

    @Immutable
    data class Link(val children: List<InlineToken>, val url: String, val external: Boolean) : InlineToken
}

fun InlineToken.plainText(): String = when (this) {
    is InlineToken.Text -> text
    is InlineToken.Code -> code
    is InlineToken.Bold -> children.joinToString("") { it.plainText() }
    is InlineToken.Italic -> children.joinToString("") { it.plainText() }
    is InlineToken.Strike -> children.joinToString("") { it.plainText() }
    is InlineToken.Link -> children.joinToString("") { it.plainText() }
}

@Immutable
data class InlineImageBoxSize(
    val width: Int,
    val height: Int,
)

data class ChatListAutoFormatResult(
    val text: String,
    val selectionStart: Int,
    val selectionEnd: Int,
    val changed: Boolean,
)

data class MinimalTextDiff(
    val start: Int,
    val end: Int,
    val replacement: String,
)

data class BackgroundThreadsPillState(val count: Int, val needsInput: Boolean)

object ChatLogic {
    const val RECENT_PILL_SECONDS = 30 * 60

    fun backgroundThreadsPill(
        threads: List<ChatBackgroundThread>,
        lastSeenRecentTs: Double,
        nowSec: Double,
    ): BackgroundThreadsPillState? {
        val active = threads.count { it.active }
        if (active > 0) return BackgroundThreadsPillState(active, threads.any { it.state == "needs_input" })
        val newest = threads.mapNotNull { it.settledAt }.maxOrNull() ?: return null
        if (newest <= lastSeenRecentTs || nowSec - newest >= RECENT_PILL_SECONDS) return null
        return BackgroundThreadsPillState(0, false)
    }


    private val chatJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private val chatApiPathSuffixRe = Regex("""/pc/api/chat.*$""", RegexOption.IGNORE_CASE)
    private val trailingSlashRe = Regex("""/+$""")
    private val httpSchemeRe = Regex("""^https?://""", RegexOption.IGNORE_CASE)
    private val httpHostRe = Regex("""^https?://[^/\s]+""", RegexOption.IGNORE_CASE)
    private val t3ThreadSchemeRe = Regex("""^t3-thread://v2/([^/]+)/(.+)$""", RegexOption.IGNORE_CASE)
    private val t3ThreadWebRe = Regex("""^https?://app\.t3\.codes/threads/([^/\s]+)/([^/\s?#]+)""", RegexOption.IGNORE_CASE)
    private val unicodeBulletLineRe = Regex("""^([ \t]*)•[ \t]+""", RegexOption.MULTILINE)
    private val tableAlignCellRe = Regex("""^:?-{1,}:?$""")
    private val dataImageBase64Re = Regex("""^data:image/[a-z0-9.+-]+;base64,""", RegexOption.IGNORE_CASE)
    private val relativePathRe = Regex("""^/[^\s]*$""")
    private val codeFenceRe = Regex("""```(?:([a-zA-Z0-9_+#.-]+)[ \t]*\r?\n|[ \t]*\r?\n)?([\s\S]*?)```""")
    private val detailsBlockRe = Regex(
        """<details(\s[^>]*)?>\s*(?:<summary[^>]*>([\s\S]*?)</summary>)?([\s\S]*?)</details>""",
        setOf(RegexOption.IGNORE_CASE),
    )
    private val htmlTagStripRe = Regex("""<[^>]+>""")
    private val linkUrlSchemeRe = Regex("""^[a-zA-Z][a-zA-Z0-9+.-]*://""")
    private const val MAX_INLINE_DEPTH = 8
    private val chatTimeFormatter = DateTimeFormatter.ofPattern("h:mm a", Locale.US)
    private val chatDateFormatter = DateTimeFormatter.ofPattern("MMM d", Locale.US)
    private val geminiLabelRe = Regex("""^Gemini\s+[\d.]+\s+(.+)$""", RegexOption.IGNORE_CASE)
    private val orchestratorLabelRe = Regex("""^Orchestrator\b""", RegexOption.IGNORE_CASE)
    private val parenCaptureRe = Regex("""\(([^)]+)\)""")
    private val claudeLabelRe = Regex("""^([A-Za-z]+)\s+[\d.]+$""")
    private val orderedListRe = Regex("""^([ \t]*)(\d+)([.)]) (.*)$""")
    private val bulletListRe = Regex("""^([ \t]*)([-*•]) (.*)$""")
    private val whitespaceRe = Regex("""\s+""")

    /**
     * Stable list key for a [ChatMessage] so an optimistic user bubble keeps the exact same key
     * once confirmed by the server (preventing item remount and scroll jumps mid-send).
     */
    fun getChatMessageKey(msg: ChatMessage): String {
        if (msg.role == ChatRoles.USER && !msg.clientId.isNullOrBlank()) {
            return "u:${msg.clientId}"
        }
        return msg.id
    }

    /** Collapse the server's busy signals into the single phase the chat renders. */
    fun activityPhase(running: Boolean, sending: Boolean, busyKind: String?): ChatActivityPhase = when {
        sending -> ChatActivityPhase.REPLYING
        !running -> ChatActivityPhase.IDLE
        busyKind == ChatBusyKinds.WAITING_FOR_CHILDREN -> ChatActivityPhase.BACKGROUND
        else -> ChatActivityPhase.REPLYING
    }

    /**
     * Builds the rendered list, inserting a synthetic thinking/activity item whenever a reply is
     * in flight and no pending assistant message already exists.
     *
     * All currently-queued user messages (`msg.isUser && (msg.queued || msg.id in queuedIds)`)
     * render BELOW the active turn's live thinking trace so visual order always matches execution
     * order, even when a later queued message is steered ahead of an earlier queued one or an
     * unsolicited assistant message arrives mid-turn.
     *
     * While [waitingOnBackground] the reply is finished: any message still marked streaming renders
     * as done and the synthetic item (the background-work card) carries no work-log progress.
     */
    fun buildChatListItems(
        messages: List<ChatMessage>,
        running: Boolean,
        sending: Boolean,
        engine: String,
        activeProgress: ChatProgress? = null,
        queuedIds: Set<String> = emptySet(),
        waitingOnBackground: Boolean = false,
    ): List<ChatMessage> {
        if (!running && !sending) {
            return messages
        }
        val hasPendingOrStreaming = !waitingOnBackground && messages.any {
            it.status == ChatStatuses.PENDING || it.status == ChatStatuses.STREAMING
        }
        val activeItems = ArrayList<ChatMessage>(messages.size + 1)
        val queuedItems = ArrayList<ChatMessage>()
        for (msg in messages) {
            val isQueuedUser = msg.isUser && (msg.queued || msg.id in queuedIds)
            if (isQueuedUser) {
                queuedItems.add(msg)
            } else if (waitingOnBackground && msg.isPending) {
                continue
            } else if (waitingOnBackground && msg.isStreaming) {
                activeItems.add(msg.copy(status = ChatStatuses.DONE))
            } else {
                activeItems.add(msg)
            }
        }
        if (!hasPendingOrStreaming) {
            activeItems.add(
                ChatMessage(
                    id = THINKING_INDICATOR_ID,
                    role = ChatRoles.ASSISTANT,
                    engine = activeProgress?.engine ?: engine,
                    text = "",
                    createdAt = activeProgress?.started ?: 0.0,
                    status = ChatStatuses.PENDING,
                    progress = if (waitingOnBackground) null else activeProgress,
                    optimistic = true,
                )
            )
        }
        activeItems.addAll(queuedItems)
        return activeItems
    }

    fun normalizeChatUrl(raw: String): String {
        val trimmed = raw.trim().replace(trailingSlashRe, "")
        if (trimmed.isEmpty()) return ""
        return trimmed.replace(chatApiPathSuffixRe, "").replace(trailingSlashRe, "")
    }

    fun resolveChatTarget(
        defaultBaseUrl: String,
        customUrl: String,
        customToken: String,
    ): ChatTarget {
        val cleanCustom = normalizeChatUrl(customUrl)
        val cleanToken = customToken.trim()
        if (cleanCustom.isNotEmpty()) {
            val headers = if (cleanToken.isNotEmpty()) {
                mapOf("Authorization" to "Bearer $cleanToken")
            } else {
                emptyMap()
            }
            return ChatTarget(baseUrl = cleanCustom, headers = headers, custom = true)
        }
        return ChatTarget(
            baseUrl = defaultBaseUrl.trim().replace(trailingSlashRe, ""),
            headers = emptyMap(),
            custom = false,
        )
    }

    /**
     * Resolves relative and absolute attachment/image URLs, attaching the chat Bearer token ONLY
     * when the target URL belongs to the configured custom chat origin.
     */
    fun buildChatAttachmentSource(
        url: String,
        defaultBaseUrl: String,
        customUrl: String,
        customToken: String,
    ): ChatAttachmentSource {
        val target = resolveChatTarget(defaultBaseUrl, customUrl, customToken)
        val trimmed = url.trim()
        val isAbsolute = httpSchemeRe.containsMatchIn(trimmed)
        val uri = if (isAbsolute) {
            trimmed
        } else {
            val path = if (trimmed.startsWith("/")) trimmed else "/$trimmed"
            "${target.baseUrl}$path"
        }
        if (target.headers.isEmpty()) return ChatAttachmentSource(uri = uri)
        if (!isAbsolute) return ChatAttachmentSource(uri = uri, headers = target.headers)
        val baseLower = target.baseUrl.lowercase(Locale.US)
        val uriLower = uri.lowercase(Locale.US)
        return if (uriLower == baseLower || uriLower.startsWith("$baseLower/")) {
            ChatAttachmentSource(uri = uri, headers = target.headers)
        } else {
            ChatAttachmentSource(uri = uri)
        }
    }

    fun makeClientId(nowMs: Long = System.currentTimeMillis()): String {
        val rand = UUID.randomUUID().toString().replace("-", "").take(8)
        return "c-$nowMs-$rand"
    }

    /**
     * Merge server messages with any still-in-flight optimistic messages, deduplicating by id and
     * client_id and keeping chronological order.
     */
    fun mergeChatMessages(
        current: List<ChatMessage>,
        incoming: List<ChatMessage>,
    ): List<ChatMessage> {
        val seenIds = HashSet<String>(incoming.size + current.size)
        val seenClientIds = HashSet<String>()
        val merged = ArrayList<ChatMessage>(incoming.size + current.size)

        for (m in incoming) {
            if (!seenIds.add(m.id)) continue
            m.clientId?.takeIf { it.isNotEmpty() }?.let { seenClientIds.add(it) }
            merged.add(m.copy(optimistic = false, pushSeeded = false))
        }

        for (m in current) {
            if (!m.optimistic) continue
            if (seenIds.contains(m.id)) continue
            val cid = m.clientId
            if (!cid.isNullOrEmpty() && seenClientIds.contains(cid)) continue
            val legacyReply = m.replyToLegacyId()
            if (legacyReply != null && seenClientIds.contains(legacyReply)) continue
            merged.add(m)
        }

        merged.sortBy { it.createdAt }
        return merged
    }

    /** Also clear embedded quotes, even if the deleted target was outside the loaded page. */
    fun withoutDeleted(messages: List<ChatMessage>, ids: Set<String>): List<ChatMessage> {
        if (ids.isEmpty()) return messages
        return messages.mapNotNull { message ->
            when {
                message.id in ids -> null
                message.replyTo == null -> message
                (message.replyToLegacyId() ?: message.replyRef()?.id)?.let { it in ids } == true ->
                    message.copy(replyTo = null, replyDeleted = true)
                else -> message
            }
        }
    }

    /** Prepend older paginated messages without duplicating existing IDs. */
    fun prependOlderMessages(
        older: List<ChatMessage>,
        current: List<ChatMessage>,
    ): List<ChatMessage> {
        val existingIds = current.mapTo(HashSet(current.size)) { it.id }
        val prefix = older.filter { it.id !in existingIds }
        val merged = prefix + current
        // A page fetched to reach one message can also fill a gap inside the loaded range.
        val overlaps = prefix.isNotEmpty() && current.isNotEmpty() &&
            prefix.last().createdAt > current.first().createdAt
        return if (overlaps) merged.sortedBy { it.createdAt } else merged
    }

    /**
     * Merge delta-synced messages (`GET /pc/api/chat/messages?after=<id>`) into the existing
     * timeline without dropping older messages, deduplicating by id and client_id.
     */
    fun mergeDeltaMessages(
        current: List<ChatMessage>,
        incoming: List<ChatMessage>,
    ): List<ChatMessage> {
        if (incoming.isEmpty()) return current
        var acc = current
        for (msg in incoming) {
            acc = upsertChatMessage(acc, msg)
        }
        return acc
    }

    fun shouldPollChat(
        messages: List<ChatMessage>,
        running: Boolean,
        isForeground: Boolean,
        sseConnected: Boolean = false,
    ): Boolean {
        if (!isForeground) return false
        if (sseConnected) return false
        if (running) return true
        return messages.any {
            it.status == ChatStatuses.PENDING || it.status == ChatStatuses.STREAMING || it.queued
        }
    }

    /** Returns true when a user message should show the clickable "Send now" steering action. */
    fun canSteerQueuedMessage(msg: ChatMessage, running: Boolean): Boolean =
        running && msg.role == ChatRoles.USER && msg.queued && !msg.optimistic

    /**
     * Returns the ID of the most recent authoritative (non-optimistic, non-streaming, non-queued,
     * non-push-seeded) message, suitable as an `?after=<id>` delta-sync cursor.
     *
     * Skipping `pushSeeded` messages ensures a delta sync always pulls the full authoritative
     * server copy (attachments, progress work-log, full markdown) to reconcile any push seed.
     */
    fun latestAuthoritativeMessageId(messages: List<ChatMessage>): String? =
        messages.lastOrNull {
            !it.optimistic && !it.isPending && !it.isStreaming && !it.queued && !it.pushSeeded
        }?.id

    /**
     * Upsert a push-seeded message (`pushSeeded = true`) from an FCM data payload without ever
     * downgrading an already-authoritative message with the same ID.
     */
    fun upsertPushSeedMessage(
        current: List<ChatMessage>,
        seed: ChatMessage,
    ): List<ChatMessage> {
        val existing = current.firstOrNull { it.id == seed.id }
        if (existing != null && !existing.optimistic && !existing.isStreaming && !existing.pushSeeded) {
            return current
        }
        val normalized = seed.copy(optimistic = false, pushSeeded = true)
        var replaced = false
        val next = ArrayList<ChatMessage>(current.size + 1)
        for (m in current) {
            if (m.id == normalized.id) {
                if (!replaced) {
                    next.add(normalized)
                    replaced = true
                }
                continue
            }
            next.add(m)
        }
        if (!replaced) {
            next.add(normalized)
        }
        next.sortBy { it.createdAt }
        return next
    }

    /**
     * Apply a single incoming server message (new or updated) to the local chat list,
     * deduplicating by ID or user `client_id` and removing any superseded placeholder.
     */
    fun upsertChatMessage(
        current: List<ChatMessage>,
        incoming: ChatMessage,
        removedId: String? = null,
    ): List<ChatMessage> {
        val normalized = incoming.copy(optimistic = false, pushSeeded = false)
        var replaced = false
        val next = ArrayList<ChatMessage>(current.size + 1)

        for (m in current) {
            if (removedId != null && m.id == removedId) continue
            val sameId = m.id == normalized.id
            val sameClientId =
                !normalized.clientId.isNullOrEmpty() &&
                    m.role == ChatRoles.USER &&
                    normalized.role == ChatRoles.USER &&
                    m.clientId == normalized.clientId
            if (sameId || sameClientId) {
                if (!replaced) {
                    next.add(normalized)
                    replaced = true
                }
                continue
            }
            next.add(m)
        }
        if (!replaced) {
            next.add(normalized)
        }
        next.sortBy { it.createdAt }
        return next
    }

    /**
     * Reconcile local `queued` flags with the authoritative server `queued_ids` list from an SSE
     * snapshot, without reverting messages that are currently being optimistically steered.
     */
    fun reconcileQueuedMessages(
        current: List<ChatMessage>,
        queuedIds: Collection<String>,
        running: Boolean,
        optimisticSteeredIds: Set<String> = emptySet(),
    ): List<ChatMessage> {
        val queuedSet = if (running) queuedIds.toHashSet() else emptySet()
        var changed = false
        val next = current.map { m ->
            if (m.role != ChatRoles.USER || m.optimistic) return@map m
            if (m.id in optimisticSteeredIds) {
                if (!m.queued) return@map m
                changed = true
                return@map m.copy(queued = false, steered = true)
            }
            val shouldBeQueued = m.id in queuedSet
            if (m.queued == shouldBeQueued) return@map m
            changed = true
            m.copy(queued = shouldBeQueued)
        }
        return if (changed) next else current
    }

    /**
     * Optimistically mark a queued user message as steered immediately upon tapping "Send now",
     * positioning its timestamp after any existing non-queued messages so it immediately lands in
     * its true causal order (e.g., after any intermediate assistant updates or prior steers).
     */
    fun applyOptimisticSteer(
        current: List<ChatMessage>,
        messageId: String,
    ): List<ChatMessage> {
        val target = current.firstOrNull { it.role == ChatRoles.USER && it.id == messageId } ?: return current
        if (!target.queued && target.steered) return current
        val maxNonQueuedTs = current
            .asSequence()
            .filterNot { it.id == messageId || (it.isUser && it.queued) }
            .maxOfOrNull { it.createdAt }
            ?: 0.0
        val nextTs = if (maxNonQueuedTs > 0.0) max(target.createdAt, maxNonQueuedTs + 0.001) else target.createdAt
        val next = current.mapTo(ArrayList(current.size)) { m ->
            if (m.role == ChatRoles.USER && m.id == messageId) {
                m.copy(queued = false, steered = true, createdAt = nextTs)
            } else {
                m
            }
        }
        next.sortBy { it.createdAt }
        return next
    }

    /** Roll back an optimistic steer when the steer request fails. */
    fun rollbackOptimisticSteer(
        current: List<ChatMessage>,
        messageId: String,
        stillRunning: Boolean,
    ): List<ChatMessage> {
        var changed = false
        val next = current.map { m ->
            if (m.role != ChatRoles.USER || m.id != messageId) return@map m
            if (m.queued == stillRunning && !m.steered) return@map m
            changed = true
            m.copy(queued = stillRunning, steered = false)
        }
        return if (changed) next else current
    }

    /**
     * Prevent incoming polling/SSE updates from flickering an in-flight optimistically steered
     * message back to `queued = true` (or back before newer non-queued messages) before the
     * steer HTTP request completes.
     */
    fun preserveOptimisticSteers(
        current: List<ChatMessage>,
        optimisticSteeredIds: Set<String>,
    ): List<ChatMessage> {
        if (optimisticSteeredIds.isEmpty()) return current
        val maxNonQueuedTs = current
            .asSequence()
            .filterNot { it.id in optimisticSteeredIds || (it.isUser && it.queued) }
            .maxOfOrNull { it.createdAt }
            ?: 0.0
        var changed = false
        var bumpedTs = maxNonQueuedTs
        val next = current.mapTo(ArrayList(current.size)) { m ->
            if (m.role != ChatRoles.USER || m.id !in optimisticSteeredIds) return@mapTo m
            val targetTs = if (bumpedTs > 0.0 && m.createdAt <= bumpedTs) {
                bumpedTs += 0.001
                bumpedTs
            } else {
                m.createdAt
            }
            if (!m.queued && m.steered && m.createdAt == targetTs) return@mapTo m
            changed = true
            m.copy(queued = false, steered = true, createdAt = targetTs)
        }
        if (!changed) return current
        next.sortBy { it.createdAt }
        return next
    }

    /** Normalize an epoch timestamp in seconds or milliseconds into positive epoch seconds. */
    fun normalizeEpochSeconds(raw: Double?): Double? {
        if (raw == null || raw <= 0.0 || raw.isNaN() || raw.isInfinite()) return null
        return if (raw > 1e12) raw / 1000.0 else raw
    }

    /**
     * Resolve the stable start timestamp (epoch seconds) for the live activity indicator.
     * Prefers `progress.started` for active local runs, falling back to server `busySince`
     * when externally busy (e.g. waiting on background tasks).
     */
    fun resolveActivityStartedSec(progress: ChatProgress?, busySince: Double?): Double {
        normalizeEpochSeconds(progress?.started)?.let { return it }
        return normalizeEpochSeconds(busySince) ?: 0.0
    }

    /**
     * Merge incoming live activity/progress updates while preserving step history if an
     * incremental update arrives for the same run.
     */
    fun mergeProgress(existing: ChatProgress?, incoming: ChatProgress?): ChatProgress? {
        if (incoming == null) return null
        if (existing == null || existing.started != incoming.started) return incoming
        if (incoming.steps.size >= existing.steps.size) return incoming
        val existingTexts = existing.steps.mapTo(HashSet()) { "${it.t}:${it.text}" }
        val mergedSteps = existing.steps + incoming.steps.filter { "${it.t}:${it.text}" !in existingTexts }
        return incoming.copy(steps = mergedSteps)
    }

    private fun JsonObject.idSet(key: String): Set<String> =
        (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.toSet().orEmpty()

    private fun JsonElement?.stringList(): List<String>? =
        (this as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }

    private fun JsonObject.reactionMap(key: String): Map<String, List<String>> =
        (this[key] as? JsonObject)?.entries?.mapNotNull { (id, v) -> v.stringList()?.let { id to it } }?.toMap().orEmpty()

    /** Apply authoritative reaction lists by message ID; unknown IDs and unchanged lists are skipped. */
    fun withReactions(messages: List<ChatMessage>, reactions: Map<String, List<String>>): List<ChatMessage> {
        if (reactions.isEmpty()) return messages
        var changed = false
        val out = messages.map { m ->
            val next = reactions[m.id]
            if (next != null && next != m.reactions) {
                changed = true
                m.copy(reactions = next)
            } else {
                m
            }
        }
        return if (changed) out else messages
    }

    /** Quick reactions offered on long-press, in display order. */
    val QUICK_REACTIONS: List<String> = listOf("\u2764\uFE0F", "\uD83D\uDE02", "\uD83D\uDC4D", "\uD83D\uDD25", "\uD83D\uDE2D", "\uD83D\uDE4F")

    fun toggledReactions(current: List<String>, emoji: String): List<String> =
        if (emoji in current) current - emoji else current + emoji

    /** Parse complete SSE event blocks from a raw text buffer for `/pc/api/chat/events`. */
    fun parseChatSseBlocks(buf: String, json: Json = chatJson): ChatSseParseResult {
        val events = mutableListOf<ChatSseEvent>()
        var lastEventId: String? = null
        val normalized = if (buf.indexOf('\r') >= 0) buf.replace("\r\n", "\n") else buf
        var blockStart = 0

        while (true) {
            val sepIdx = normalized.indexOf("\n\n", blockStart)
            if (sepIdx < 0) break

            var eventName = "message"
            var blockId: String? = null
            var singleData: String? = null
            var multiData: StringBuilder? = null
            var lineStart = blockStart
            while (lineStart <= sepIdx) {
                val nlIdx = normalized.indexOf('\n', lineStart)
                val lineEnd = if (nlIdx < 0 || nlIdx > sepIdx) sepIdx else nlIdx
                if (lineEnd > lineStart && normalized[lineStart] != ':') {
                    if (normalized.regionMatches(lineStart, "data:", 0, 5)) {
                        var valStart = lineStart + 5
                        if (valStart < lineEnd && normalized[valStart] == ' ') valStart += 1
                        val chunk = normalized.substring(valStart, lineEnd)
                        if (singleData == null && multiData == null) {
                            singleData = chunk
                        } else {
                            val sb = multiData ?: StringBuilder(singleData!!.length + chunk.length + 1).apply {
                                append(singleData)
                                singleData = null
                            }.also { multiData = it }
                            sb.append('\n').append(chunk)
                        }
                    } else if (normalized.regionMatches(lineStart, "event:", 0, 6)) {
                        eventName = normalized.substring(lineStart + 6, lineEnd).trim()
                    } else if (normalized.regionMatches(lineStart, "id:", 0, 3)) {
                        val parsedId = normalized.substring(lineStart + 3, lineEnd).trim()
                        if (parsedId.isNotEmpty()) blockId = parsedId
                    }
                }
                if (nlIdx < 0 || nlIdx >= sepIdx) break
                lineStart = nlIdx + 1
            }
            blockStart = sepIdx + 2
            if (blockId != null) {
                lastEventId = blockId
            }
            val payloadStr = multiData?.toString() ?: singleData ?: continue
            val obj = try {
                json.parseToJsonElement(payloadStr) as? JsonObject
            } catch (_: Exception) {
                null
            } ?: continue

            val blockEventId = blockId?.toLongOrNull()

            val captainStatus = if ((obj["t3_captains_enabled"] as? JsonPrimitive)?.booleanOrNull == true) {
                (obj["user_status_update"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            } else null

            when (eventName) {
                "snapshot" -> {
                    val engine = ChatEngines.normalize((obj["engine"] as? JsonPrimitive)?.contentOrNull)
                    val running = (obj["running"] as? JsonPrimitive)?.booleanOrNull ?: false
                    val progress = obj["progress"]?.takeIf { it !is JsonNull }?.let {
                        runCatching { json.decodeFromJsonElement<ChatProgress>(it) }.getOrNull()
                    }
                    val streaming = obj["streaming"]?.takeIf { it !is JsonNull }?.let {
                        runCatching { json.decodeFromJsonElement<ChatMessage>(it) }.getOrNull()
                    }
                    val queuedIds = (obj["queued_ids"] as? JsonArray)
                        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                        ?: emptyList()
                    val lastEvId = (obj["last_event_id"] as? JsonPrimitive)?.longOrNull
                    val replayGap = (obj["replay_gap"] as? JsonPrimitive)?.booleanOrNull ?: false
                    val serverId = (obj["server_id"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                    val busyKind = (obj["busy_kind"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                    val busyReason = (obj["busy_reason"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                    val busySince = normalizeEpochSeconds((obj["busy_since"] as? JsonPrimitive)?.doubleOrNull)
                    val backgroundTasks = (obj["background_tasks"] as? JsonArray)
                        ?.mapNotNull { el -> runCatching { json.decodeFromJsonElement<ChatBackgroundTask>(el) }.getOrNull() }
                        ?.filter { it.title.isNotBlank() || !it.threadId.isNullOrBlank() }
                        ?: emptyList()
                    val ts = (obj["ts"] as? JsonPrimitive)?.longOrNull ?: 0L
                    val pendingInputs = (obj["pendingInputs"] as? JsonArray)
                        ?.let { arr -> PendingInputParser.parseAll(arr.mapNotNull { it as? JsonObject }) }
                    val queuedRuns = (obj["queuedRuns"] as? JsonArray)
                        ?.mapNotNull { el -> (el as? JsonObject)?.let { QueuedRunParser.parse(it) } }
                    val browserHandoffs = (obj["browser_handoffs"] as? JsonArray)
                        ?.mapNotNull { el ->
                            runCatching { json.decodeFromJsonElement<BrowserHandoffSession>(el) }.getOrNull()
                        }
                        ?.filter { it.id.isNotBlank() && it.isActive }
                    events.add(
                        ChatSseEvent.Snapshot(
                            engine = engine,
                            running = running,
                            progress = progress,
                            queuedIds = queuedIds,
                            ts = ts,
                            streaming = streaming,
                            lastEventId = lastEvId,
                            replayGap = replayGap,
                            busyKind = busyKind,
                            busyReason = busyReason,
                            captainStatus = captainStatus,
                            busySince = busySince,
                            backgroundTasks = backgroundTasks,
                            threads = (obj["threads"] as? JsonArray)?.mapNotNull {
                                runCatching { json.decodeFromJsonElement<ChatBackgroundThread>(it) }.getOrNull()
                            }.orEmpty(),
                            threadsRev = (obj["threads_rev"] as? JsonPrimitive)?.longOrNull ?: 0L,
                            pendingInputs = pendingInputs,
                            queuedRuns = queuedRuns,
                            browserHandoffs = browserHandoffs,
                            serverId = serverId,
                            deletedIds = obj.idSet("deleted_ids"),
                            deletedAttachmentIds = obj.idSet("deleted_attachment_ids"),
                            messageReactions = obj.reactionMap("message_reactions"),
                        )
                    )
                }

                "browser_handoff" -> {
                    val hoEvent = (obj["event"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    val session = obj["session"]?.takeIf { it !is JsonNull }?.let {
                        runCatching { json.decodeFromJsonElement<BrowserHandoffSession>(it) }.getOrNull()
                    }
                    val sessions = (obj["sessions"] as? JsonArray)
                        ?.mapNotNull { el ->
                            runCatching { json.decodeFromJsonElement<BrowserHandoffSession>(el) }.getOrNull()
                        }
                        ?.filter { it.id.isNotBlank() && it.isActive }
                        ?: emptyList()
                    events.add(
                        ChatSseEvent.BrowserHandoff(
                            event = hoEvent,
                            session = session,
                            sessions = sessions,
                            ts = (obj["ts"] as? JsonPrimitive)?.longOrNull ?: 0L,
                            eventId = blockEventId,
                        ),
                    )
                }

                "threads" -> {
                    val update = runCatching { json.decodeFromJsonElement<ChatSseEvent.Threads>(obj) }.getOrNull()
                    if (update != null) events.add(update.copy(eventId = blockEventId))
                }

                "pending_inputs" -> {
                    val inputs = (obj["pendingInputs"] as? JsonArray)
                        ?.let { arr -> PendingInputParser.parseAll(arr.mapNotNull { it as? JsonObject }) }
                        ?: emptyList()
                    val bg = (obj["backgroundTasks"] as? JsonArray)
                        ?.mapNotNull { el -> runCatching { json.decodeFromJsonElement<ChatBackgroundTask>(el) }.getOrNull() }
                        ?.filter { it.title.isNotBlank() || !it.threadId.isNullOrBlank() }
                        ?: emptyList()
                    events.add(
                        ChatSseEvent.PendingInputs(
                            inputs = inputs,
                            backgroundTasks = bg,
                            ts = (obj["ts"] as? JsonPrimitive)?.longOrNull ?: 0L,
                            eventId = blockEventId,
                        ),
                    )
                }

                "queue" -> {
                    val items = (obj["items"] as? JsonArray)
                        ?.mapNotNull { el -> (el as? JsonObject)?.let { QueuedRunParser.parse(it) } }
                        ?: emptyList()
                    events.add(
                        ChatSseEvent.Queue(
                            items = items,
                            ts = (obj["ts"] as? JsonPrimitive)?.longOrNull ?: 0L,
                            eventId = blockEventId,
                        ),
                    )
                }

                "delta" -> {
                    val id = (obj["id"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    val text = (obj["text"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val htmlRenders = (obj["htmlRenders"] as? JsonArray)
                        ?.mapNotNull { el ->
                            runCatching { json.decodeFromJsonElement<HtmlRenderPayload>(el) }.getOrNull()
                        }
                        ?.filter { it.html.isNotBlank() }
                        ?: emptyList()
                    if (id.isNotEmpty() && (text.isNotEmpty() || htmlRenders.isNotEmpty())) {
                        val replyTo = (obj["reply_to"] as? JsonPrimitive)?.contentOrNull
                        val engineRaw = (obj["engine"] as? JsonPrimitive)?.contentOrNull
                        val engine = when (engineRaw?.lowercase(Locale.US)) {
                            ChatEngines.GEMINI -> ChatEngines.GEMINI
                            ChatEngines.CLAUDE -> ChatEngines.CLAUDE
                            ChatEngines.KIRO -> ChatEngines.KIRO
                            ChatEngines.CODEX -> ChatEngines.CODEX
                            ChatEngines.ASSISTANT -> ChatEngines.ASSISTANT
                            else -> null
                        }
                        val delta = (obj["delta"] as? JsonPrimitive)?.contentOrNull
                        val createdAt = (obj["created_at"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
                        val running = (obj["running"] as? JsonPrimitive)?.booleanOrNull ?: true
                        val ts = (obj["ts"] as? JsonPrimitive)?.longOrNull ?: 0L
                        events.add(
                            ChatSseEvent.Delta(
                                id = id,
                                replyTo = replyTo,
                                engine = engine,
                                text = text,
                                delta = delta,
                                createdAt = createdAt,
                                running = running,
                                ts = ts,
                                htmlRenders = htmlRenders,
                                eventId = blockEventId,
                            )
                        )
                    }
                }

                "message" -> {
                    val msgEl = obj["message"] as? JsonObject ?: continue
                    val message = runCatching { json.decodeFromJsonElement<ChatMessage>(msgEl) }.getOrNull()
                        ?: continue
                    val running = (obj["running"] as? JsonPrimitive)?.booleanOrNull ?: false
                    val engineRaw = (obj["engine"] as? JsonPrimitive)?.contentOrNull
                    val engine = when (engineRaw?.lowercase(Locale.US)) {
                        ChatEngines.GEMINI -> ChatEngines.GEMINI
                        ChatEngines.CLAUDE -> ChatEngines.CLAUDE
                        ChatEngines.KIRO -> ChatEngines.KIRO
                        ChatEngines.CODEX -> ChatEngines.CODEX
                        ChatEngines.ASSISTANT -> ChatEngines.ASSISTANT
                        else -> null
                    }
                    val hasProgressField = obj.containsKey("progress")
                    val progress = obj["progress"]?.takeIf { it !is JsonNull }?.let {
                        runCatching { json.decodeFromJsonElement<ChatProgress>(it) }.getOrNull()
                    }
                    val steered = (obj["steered"] as? JsonPrimitive)?.booleanOrNull
                    val removedId = (obj["removed_message_id"] as? JsonPrimitive)?.contentOrNull
                    val ts = (obj["ts"] as? JsonPrimitive)?.longOrNull ?: 0L
                    events.add(
                        ChatSseEvent.Message(
                            message = message,
                            running = running,
                            engine = engine,
                            progress = progress,
                            hasProgressField = hasProgressField,
                            steered = steered,
                            removedMessageId = removedId,
                            ts = ts,
                            eventId = blockEventId,
                        )
                    )
                }

                "progress" -> {
                    val running = (obj["running"] as? JsonPrimitive)?.booleanOrNull ?: false
                    val progress = obj["progress"]?.takeIf { it !is JsonNull }?.let {
                        runCatching { json.decodeFromJsonElement<ChatProgress>(it) }.getOrNull()
                    }
                    val ts = (obj["ts"] as? JsonPrimitive)?.longOrNull ?: 0L
                    events.add(
                        ChatSseEvent.Progress(
                            running = running,
                            progress = progress,
                            ts = ts,
                            eventId = blockEventId,
                        )
                    )
                }

                "message_deleted" -> {
                    val id = (obj["id"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    if (id.isNotEmpty()) {
                        val ts = (obj["ts"] as? JsonPrimitive)?.longOrNull ?: 0L
                        val attachments = obj.idSet("deleted_attachment_ids")
                        events.add(ChatSseEvent.MessageDeleted(id, ts, blockEventId, attachments))
                    }
                }

                "message_reaction" -> {
                    val id = (obj["id"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    val reactions = obj["reactions"].stringList()
                    if (id.isNotEmpty() && reactions != null) {
                        val ts = (obj["ts"] as? JsonPrimitive)?.longOrNull ?: 0L
                        events.add(ChatSseEvent.MessageReaction(id, reactions, ts, blockEventId))
                    }
                }

                "state" -> {
                    val running = (obj["running"] as? JsonPrimitive)?.booleanOrNull ?: false
                    val engineRaw = (obj["engine"] as? JsonPrimitive)?.contentOrNull
                    val engine = when (engineRaw?.lowercase(Locale.US)) {
                        ChatEngines.GEMINI -> ChatEngines.GEMINI
                        ChatEngines.CLAUDE -> ChatEngines.CLAUDE
                        ChatEngines.KIRO -> ChatEngines.KIRO
                        ChatEngines.CODEX -> ChatEngines.CODEX
                        ChatEngines.ASSISTANT -> ChatEngines.ASSISTANT
                        else -> null
                    }
                    val queuedIds = (obj["queued_ids"] as? JsonArray)
                        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                        ?: emptyList()
                    val busyKind = (obj["busy_kind"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                    val busyReason = (obj["busy_reason"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                    val busySince = normalizeEpochSeconds((obj["busy_since"] as? JsonPrimitive)?.doubleOrNull)
                    val backgroundTasks = (obj["background_tasks"] as? JsonArray)
                        ?.mapNotNull { el -> runCatching { json.decodeFromJsonElement<ChatBackgroundTask>(el) }.getOrNull() }
                        ?.filter { it.title.isNotBlank() || !it.threadId.isNullOrBlank() }
                        ?: emptyList()
                    val ts = (obj["ts"] as? JsonPrimitive)?.longOrNull ?: 0L
                    events.add(
                        ChatSseEvent.State(
                            running = running,
                            engine = engine,
                            queuedIds = queuedIds,
                            ts = ts,
                            busyKind = busyKind,
                            busyReason = busyReason,
                            captainStatus = captainStatus,
                            busySince = busySince,
                            backgroundTasks = backgroundTasks,
                            eventId = blockEventId,
                        )
                    )
                }
            }
        }
        val rest = when {
            blockStart == 0 -> normalized
            blockStart >= normalized.length -> ""
            else -> normalized.substring(blockStart)
        }
        return ChatSseParseResult(events = events, rest = rest, lastEventId = lastEventId)
    }

    // ---------------------------------------------------------------- Links & Markdown

    fun isHttpUrl(url: String): Boolean = httpSchemeRe.containsMatchIn(url)

    fun isT3ThreadWebUrl(url: String): Boolean = t3ThreadWebRe.containsMatchIn(url.trim())

    /** Convert `t3-thread://v2/<envId>/<threadId>` into the T3 Code Android App Link URL. */
    fun resolveT3ThreadUrl(url: String): String? {
        val m = t3ThreadSchemeRe.matchEntire(url.trim()) ?: return null
        fun decodeOnce(s: String): String = try {
            URLDecoder.decode(s, StandardCharsets.UTF_8.name())
        } catch (_: Exception) {
            s
        }
        fun encodeSegment(s: String): String =
            URLEncoder.encode(s, StandardCharsets.UTF_8.name()).replace("+", "%20")

        val envId = decodeOnce(m.groupValues[1]).trim()
        val threadId = decodeOnce(m.groupValues[2]).trim()
        if (envId.isEmpty() || threadId.isEmpty()) return null
        return "https://app.t3.codes/threads/${encodeSegment(envId)}/${encodeSegment(threadId)}"
    }

    /** Extract the decoded T3 `threadId` from a `t3-thread://v2/...` or `https://app.t3.codes/threads/...` URL. */
    fun extractT3ThreadId(url: String): String? {
        val trimmed = url.trim()
        val rawId = t3ThreadSchemeRe.matchEntire(trimmed)?.groupValues?.getOrNull(2)
            ?: t3ThreadWebRe.find(trimmed)?.groupValues?.getOrNull(2)
            ?: return null
        val decoded = try {
            URLDecoder.decode(rawId, StandardCharsets.UTF_8.name())
        } catch (_: Exception) {
            rawId
        }.trim()
        return decoded.takeIf { it.isNotEmpty() }
    }

    /**
     * Thread ids of background delegates that are currently live (from `backgroundTasks`).
     * Uses both the raw `thread_id` and the id parsed from the task's `link`, so either form matches.
     */
    fun activeBackgroundThreadIds(tasks: List<ChatBackgroundTask>): Set<String> {
        if (tasks.isEmpty()) return emptySet()
        val ids = LinkedHashSet<String>()
        for (task in tasks) {
            task.threadId?.trim()?.takeIf { it.isNotEmpty() }?.let { ids += it }
            task.link?.let { extractT3ThreadId(it) }?.let { ids += it }
        }
        return ids
    }

    /**
     * Drops inline T3 link preview cards whose thread is already shown as a live background agent
     * card, so each running delegate renders exactly one card. The Markdown link text is untouched.
     */
    fun t3LinksWithoutActiveBackground(
        links: List<Pair<String, String>>,
        activeThreadIds: Set<String>,
    ): List<Pair<String, String>> {
        if (links.isEmpty() || activeThreadIds.isEmpty()) return links
        return links.filter { (_, url) ->
            val tid = extractT3ThreadId(url)
            tid == null || tid !in activeThreadIds
        }
    }

    /** Resolve a tapped Markdown/chat link URL (`http(s)` or `t3-thread://v2/...`) into an openable URL. */
    fun resolveChatLinkUrl(url: String): String? {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return null
        if (isHttpUrl(trimmed)) return trimmed
        return resolveT3ThreadUrl(trimmed)
    }

    /**
     * Resolve a local file link target (`/abs/path...` or `file:///abs/path...`) into a clean
     * copyable file path (stripping `file://` if present), or null if not a local file link.
     */
    fun resolveLocalFilePath(url: String): String? {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("file://", ignoreCase = true)) {
            return trimmed.substring(7).takeIf { it.isNotEmpty() }
        }
        if (trimmed.startsWith("/")) return trimmed
        return null
    }

    /** Convert leading Unicode bullet markers (`• item`) into CommonMark `- item`. */
    fun normalizeMarkdownForDisplay(text: String): String {
        if (text.isEmpty() || !text.contains('•')) return text
        return unicodeBulletLineRe.replace(text, "$1- ")
    }

    private fun isTrailingUrlPunct(ch: Char): Boolean = when (ch) {
        '.', ',', ';', ':', '!', '?', '\'', '"', ']', '}' -> true
        else -> false
    }

    private fun trimBareUrl(raw: String): Pair<String, String> {
        var end = raw.length
        while (end > 0) {
            val ch = raw[end - 1]
            if (ch == ')') {
                var opens = 0
                var closes = 0
                for (k in 0 until end) {
                    when (raw[k]) {
                        '(' -> opens += 1
                        ')' -> closes += 1
                    }
                }
                if (closes > opens) {
                    end -= 1
                    continue
                }
                break
            }
            if (isTrailingUrlPunct(ch)) {
                end -= 1
                continue
            }
            break
        }
        return raw.substring(0, end) to raw.substring(end)
    }

    /**
     * Starting at a backtick at [start], find the matching CommonMark code span closing backtick
     * run of the exact same length. Returns `(contentStart, contentEnd, afterCloseIndex)` or null.
     */
    private fun matchCodeSpan(text: String, start: Int): Triple<Int, Int, Int>? {
        var tickEnd = start
        while (tickEnd < text.length && text[tickEnd] == '`') tickEnd += 1
        val tickLen = tickEnd - start
        if (tickLen == 0) return null

        var k = tickEnd
        while (k < text.length) {
            if (text[k] == '`') {
                var closeEnd = k
                while (closeEnd < text.length && text[closeEnd] == '`') closeEnd += 1
                if (closeEnd - k == tickLen) {
                    return Triple(tickEnd, k, closeEnd)
                }
                k = closeEnd
            } else {
                k += 1
            }
        }
        return null
    }

    private fun normalizeCodeSpanContent(raw: String): String {
        val normalized = raw.replace("\r\n", " ").replace('\n', ' ')
        return if (
            normalized.length >= 2 &&
            normalized.startsWith(' ') &&
            normalized.endsWith(' ') &&
            normalized.any { it != ' ' }
        ) {
            normalized.substring(1, normalized.length - 1)
        } else {
            normalized
        }
    }

    /**
     * Find a matching closing double delimiter (`**` or `~~`) on the same line, skipping over
     * inline code spans. Returns `(contentEnd, afterCloseIndex)` or null.
     */
    private fun findClosingDoubleDelimiter(text: String, contentStart: Int, delimChar: Char): Pair<Int, Int>? {
        var k = contentStart
        while (k < text.length) {
            val ch = text[k]
            if (ch == '\n') return null
            if (ch == '\\' && k + 1 < text.length && isAsciiPunctuation(text[k + 1])) {
                k += 2
                continue
            }
            if (ch == '`') {
                val code = matchCodeSpan(text, k)
                if (code != null) {
                    k = code.third
                    continue
                }
                while (k < text.length && text[k] == '`') k += 1
                continue
            }
            if (ch == delimChar) {
                var runEnd = k
                while (runEnd < text.length && text[runEnd] == delimChar) runEnd += 1
                val runLen = runEnd - k
                if (runLen >= 2) {
                    // Use the trailing two delimiter chars so `***bold italic***` keeps `*...*` inside
                    val closeStart = runEnd - 2
                    if (closeStart > contentStart) {
                        return closeStart to runEnd
                    }
                }
                k = runEnd
                continue
            }
            k += 1
        }
        return null
    }

    /**
     * Find a matching closing single `*` on the same line, skipping over inline code spans and
     * requiring non-whitespace flanking characters so math like `2 * 3 * 4` stays plain text.
     */
    private fun findClosingSingleItalic(text: String, contentStart: Int): Int? {
        if (contentStart >= text.length || text[contentStart].isWhitespace() || text[contentStart] == '\n') {
            return null
        }
        var k = contentStart
        while (k < text.length) {
            val ch = text[k]
            if (ch == '\n') return null
            if (ch == '\\' && k + 1 < text.length && isAsciiPunctuation(text[k + 1])) {
                k += 2
                continue
            }
            if (ch == '`') {
                val code = matchCodeSpan(text, k)
                if (code != null) {
                    k = code.third
                    continue
                }
                while (k < text.length && text[k] == '`') k += 1
                continue
            }
            if (ch == '*') {
                var runEnd = k
                while (runEnd < text.length && text[runEnd] == '*') runEnd += 1
                val runLen = runEnd - k
                if ((runLen == 1 || runLen == 3) && k > contentStart && !text[k - 1].isWhitespace()) {
                    return runEnd - 1
                }
                k = runEnd
                continue
            }
            k += 1
        }
        return null
    }

    /**
     * Match a Markdown link `[label](scheme://url)` starting at [openBracket], respecting inline
     * code spans and balanced brackets/parentheses. Returns `(labelRaw, url, afterCloseParen)`.
     */
    private fun matchMarkdownLink(text: String, openBracket: Int): Triple<String, String, Int>? {
        var bracketDepth = 0
        var k = openBracket
        var closeBracket = -1
        while (k < text.length) {
            val ch = text[k]
            if (ch == '\n') return null
            if (ch == '\\' && k + 1 < text.length && isAsciiPunctuation(text[k + 1])) {
                k += 2
                continue
            }
            if (ch == '`') {
                val code = matchCodeSpan(text, k)
                if (code != null) {
                    k = code.third
                    continue
                }
                while (k < text.length && text[k] == '`') k += 1
                continue
            }
            if (ch == '[') {
                bracketDepth += 1
            } else if (ch == ']') {
                bracketDepth -= 1
                if (bracketDepth == 0) {
                    closeBracket = k
                    break
                }
            }
            k += 1
        }
        if (closeBracket <= openBracket + 1) return null
        if (closeBracket + 1 >= text.length || text[closeBracket + 1] != '(') return null

        val urlStart = closeBracket + 2
        var parenDepth = 0
        var u = urlStart
        var closeParen = -1
        while (u < text.length) {
            val ch = text[u]
            if (ch.isWhitespace()) return null
            if (ch == '(') {
                parenDepth += 1
            } else if (ch == ')') {
                if (parenDepth == 0) {
                    closeParen = u
                    break
                }
                parenDepth -= 1
            }
            u += 1
        }
        if (closeParen <= urlStart) return null
        val url = text.substring(urlStart, closeParen)
        if (!linkUrlSchemeRe.containsMatchIn(url) && resolveLocalFilePath(url) == null) return null
        val labelRaw = text.substring(openBracket + 1, closeBracket)
        return Triple(labelRaw, url, closeParen + 1)
    }

    private fun isAsciiPunctuation(ch: Char): Boolean =
        (ch in '!'..'/') || (ch in ':'..'@') || (ch in '['..'`') || (ch in '{'..'~')

    /**
     * Tokenize inline code (including CommonMark multi-backtick spans), Markdown links, bare
     * http(s) URLs, bold, italic, and strikethrough spans with recursive nesting.
     */
    fun parseInlineTokens(text: String): List<InlineToken> =
        parseInlineTokensInternal(text = text, depth = 0, insideLink = false)

    private fun parseInlineTokensInternal(
        text: String,
        depth: Int,
        insideLink: Boolean,
    ): List<InlineToken> {
        if (text.isEmpty()) return emptyList()
        val tokens = mutableListOf<InlineToken>()
        val textBuf = StringBuilder()

        fun flushText() {
            if (textBuf.isNotEmpty()) {
                tokens.add(InlineToken.Text(textBuf.toString()))
                textBuf.setLength(0)
            }
        }

        fun pushText(chunk: String) {
            if (chunk.isNotEmpty()) textBuf.append(chunk)
        }

        fun pushRange(start: Int, end: Int) {
            if (end > start) textBuf.append(text, start, end)
        }

        fun parseNested(inner: String, nestedInsideLink: Boolean = insideLink): List<InlineToken> =
            if (depth < MAX_INLINE_DEPTH) {
                parseInlineTokensInternal(inner, depth + 1, nestedInsideLink)
            } else {
                listOf(InlineToken.Text(inner))
            }

        var i = 0
        while (i < text.length) {
            val ch = text[i]

            // 1. CommonMark inline code span (`...`, ``...``, etc.) — verbatim content
            if (ch == '`') {
                val code = matchCodeSpan(text, i)
                if (code != null) {
                    flushText()
                    val content = normalizeCodeSpanContent(text.substring(code.first, code.second))
                    tokens.add(InlineToken.Code(content))
                    i = code.third
                    continue
                }
                var tickEnd = i
                while (tickEnd < text.length && text[tickEnd] == '`') tickEnd += 1
                pushRange(i, tickEnd)
                i = tickEnd
                continue
            }

            // 1b. CommonMark ASCII punctuation backslash escape (e.g. \&, \*, \[, \], \\)
            if (ch == '\\' && i + 1 < text.length && isAsciiPunctuation(text[i + 1])) {
                textBuf.append(text[i + 1])
                i += 2
                continue
            }

            // 2. Markdown link `[label](url)` (non-nested inside links)
            if (!insideLink && ch == '[') {
                val link = matchMarkdownLink(text, i)
                if (link != null) {
                    flushText()
                    val (labelRaw, url, afterClose) = link
                    tokens.add(
                        InlineToken.Link(
                            children = parseNested(labelRaw, nestedInsideLink = true),
                            url = url,
                            external = isHttpUrl(url),
                        )
                    )
                    i = afterClose
                    continue
                }
            }

            // 3. Bare http(s):// URL
            if (
                !insideLink &&
                (ch == 'h' || ch == 'H') &&
                (text.startsWith("http://", i, ignoreCase = true) ||
                    text.startsWith("https://", i, ignoreCase = true))
            ) {
                var end = i
                while (end < text.length && !text[end].isWhitespace() && text[end] != '<' && text[end] != '>') {
                    end += 1
                }
                val rawUrl = text.substring(i, end)
                val (cleanUrl, trailing) = trimBareUrl(rawUrl)
                if (cleanUrl.isNotEmpty() && httpHostRe.containsMatchIn(cleanUrl)) {
                    flushText()
                    tokens.add(
                        InlineToken.Link(
                            children = listOf(InlineToken.Text(cleanUrl)),
                            url = cleanUrl,
                            external = true,
                        )
                    )
                    pushText(trailing)
                    i = end
                    continue
                }
            }

            // 4. Bold `**...**`
            if (ch == '*' && i + 1 < text.length && text[i + 1] == '*') {
                if (depth < MAX_INLINE_DEPTH) {
                    val closing = findClosingDoubleDelimiter(text, i + 2, '*')
                    if (closing != null) {
                        flushText()
                        val (contentEnd, afterClose) = closing
                        tokens.add(InlineToken.Bold(parseNested(text.substring(i + 2, contentEnd))))
                        i = afterClose
                        continue
                    }
                }
                pushText("**")
                i += 2
                continue
            }

            // 5. Strikethrough `~~...~~`
            if (ch == '~' && i + 1 < text.length && text[i + 1] == '~') {
                if (depth < MAX_INLINE_DEPTH) {
                    val closing = findClosingDoubleDelimiter(text, i + 2, '~')
                    if (closing != null) {
                        flushText()
                        val (contentEnd, afterClose) = closing
                        tokens.add(InlineToken.Strike(parseNested(text.substring(i + 2, contentEnd))))
                        i = afterClose
                        continue
                    }
                }
                pushText("~~")
                i += 2
                continue
            }

            // 6. Italic `*...*`
            if (ch == '*' && depth < MAX_INLINE_DEPTH) {
                val closeIdx = findClosingSingleItalic(text, i + 1)
                if (closeIdx != null) {
                    flushText()
                    tokens.add(InlineToken.Italic(parseNested(text.substring(i + 1, closeIdx))))
                    i = closeIdx + 1
                    continue
                }
            }

            // Plain text fallback — consume up to the next potential delimiter
            val plainStart = i
            i += 1
            while (i < text.length) {
                val c = text[i]
                if (c == '`' || c == '\\' || c == '[' || c == '*' || c == '~' || c == 'h' || c == 'H') break
                i += 1
            }
            pushRange(plainStart, i)
        }

        flushText()
        return tokens
    }

    private fun collectLinks(tokens: List<InlineToken>, out: MutableList<InlineToken.Link>) {
        for (tok in tokens) {
            when (tok) {
                is InlineToken.Link -> out.add(tok)
                is InlineToken.Bold -> collectLinks(tok.children, out)
                is InlineToken.Italic -> collectLinks(tok.children, out)
                is InlineToken.Strike -> collectLinks(tok.children, out)
                is InlineToken.Text, is InlineToken.Code -> Unit
            }
        }
    }

    /** Return the first external http(s) URL in a message (ignoring code blocks, inline code, and standalone images). */
    fun extractPreviewUrl(text: String): String? {
        if (text.isBlank()) return null
        if (!text.contains("http://", ignoreCase = true) && !text.contains("https://", ignoreCase = true)) {
            return null
        }
        val links = mutableListOf<InlineToken.Link>()
        for (seg in parseMessageSegments(text)) {
            when (seg) {
                is MessageSegment.Text -> {
                    if (!seg.text.contains("http://", ignoreCase = true) &&
                        !seg.text.contains("https://", ignoreCase = true)
                    ) {
                        continue
                    }
                    links.clear()
                    collectLinks(parseInlineTokens(seg.text), links)
                    links.firstOrNull { it.external }?.let { return it.url }
                }

                is MessageSegment.Table -> {
                    for (cell in seg.headers) {
                        if (!cell.contains("http://", ignoreCase = true) &&
                            !cell.contains("https://", ignoreCase = true)
                        ) {
                            continue
                        }
                        links.clear()
                        collectLinks(parseInlineTokens(cell), links)
                        links.firstOrNull { it.external }?.let { return it.url }
                    }
                    for (row in seg.rows) {
                        for (cell in row) {
                            if (!cell.contains("http://", ignoreCase = true) &&
                                !cell.contains("https://", ignoreCase = true)
                            ) {
                                continue
                            }
                            links.clear()
                            collectLinks(parseInlineTokens(cell), links)
                            links.firstOrNull { it.external }?.let { return it.url }
                        }
                    }
                }

                is MessageSegment.CodeBlock,
                is MessageSegment.Image,
                is MessageSegment.Details,
                -> Unit
            }
        }
        return null
    }

    /** Extract all T3 Code thread links (either `t3-thread://v2/...` or `https://app.t3.codes/threads/...`). */
    fun extractT3ThreadLinks(text: String): List<Pair<String, String>> {
        if (text.isBlank()) return emptyList()
        if (!text.contains("t3-thread://", ignoreCase = true) &&
            !text.contains("app.t3.codes/threads/", ignoreCase = true)
        ) {
            return emptyList()
        }
        val seen = LinkedHashSet<String>()
        val results = mutableListOf<Pair<String, String>>()
        val links = mutableListOf<InlineToken.Link>()
        for (seg in parseMessageSegments(text)) {
            if (seg !is MessageSegment.Text) continue
            if (!seg.text.contains("t3-thread://", ignoreCase = true) &&
                !seg.text.contains("app.t3.codes/threads/", ignoreCase = true)
            ) {
                continue
            }
            links.clear()
            collectLinks(parseInlineTokens(seg.text), links)
            for (tok in links) {
                val resolved = resolveT3ThreadUrl(tok.url)
                    ?: if (isT3ThreadWebUrl(tok.url)) tok.url else null
                if (resolved != null && seen.add(resolved)) {
                    val labelText = tok.plainText()
                    val label = labelText.takeUnless { it == tok.url || it.isBlank() } ?: "Open T3 thread"
                    results.add(label to resolved)
                }
            }
        }
        return results
    }

    /** Returns true for image URLs safe and valid to render inline. */
    fun isRenderableImageUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return false
        if (httpHostRe.containsMatchIn(trimmed)) return true
        if (relativePathRe.matches(trimmed) && !trimmed.startsWith("//")) return true
        if (dataImageBase64Re.containsMatchIn(trimmed)) return true
        return false
    }

    fun deriveImageDisplayName(alt: String, url: String): String {
        val cleanAlt = alt.trim()
        if (cleanAlt.isNotEmpty()) return cleanAlt
        val trimmed = url.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("data:", ignoreCase = true)) return "Image"
        val withoutHash = trimmed.substringBefore('#')
        val withoutQuery = withoutHash.substringBefore('?')
        val last = withoutQuery.split('/').lastOrNull { it.isNotEmpty() } ?: return "Image"
        return try {
            URLDecoder.decode(last, StandardCharsets.UTF_8.name()).trim().ifEmpty { "Image" }
        } catch (_: Exception) {
            last
        }
    }

    /**
     * Compute natural-aspect-ratio display dimensions (in dp) for an inline Markdown image:
     * fits within [containerWidth] and clamps height to [maxHeight] so portrait images are never cropped.
     */
    fun computeInlineImageSize(
        naturalWidth: Int,
        naturalHeight: Int,
        containerWidth: Int,
        maxHeight: Int = INLINE_IMAGE_MAX_HEIGHT_DP,
    ): InlineImageBoxSize {
        val safeContainerW = if (containerWidth > 0) containerWidth else 280
        val safeMaxH = if (maxHeight > 0) maxHeight else INLINE_IMAGE_MAX_HEIGHT_DP

        if (naturalWidth <= 0 || naturalHeight <= 0) {
            val placeholderW = min(safeContainerW, 280)
            val placeholderH = min(safeMaxH, (placeholderW / INLINE_IMAGE_DEFAULT_ASPECT).roundToInt())
            return InlineImageBoxSize(
                width = max(INLINE_IMAGE_MIN_WIDTH_DP, placeholderW),
                height = max(INLINE_IMAGE_MIN_HEIGHT_DP, placeholderH),
            )
        }

        val aspect = naturalWidth.toDouble() / naturalHeight.toDouble()
        var width = safeContainerW.toDouble()
        var height = width / aspect

        if (height > safeMaxH) {
            height = safeMaxH.toDouble()
            width = height * aspect
        }

        return InlineImageBoxSize(
            width = min(safeContainerW, max(INLINE_IMAGE_MIN_WIDTH_DP, width.roundToInt())),
            height = min(safeMaxH, max(INLINE_IMAGE_MIN_HEIGHT_DP, height.roundToInt())),
        )
    }

    private fun splitTableRow(line: String): List<String>? {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return null

        val pipeIndices = mutableListOf<Int>()
        var inCode = false
        var i = 0
        while (i < trimmed.length) {
            val ch = trimmed[i]
            if (ch == '\\' && !inCode && i + 1 < trimmed.length) {
                i += 2
                continue
            }
            if (ch == '`') {
                inCode = !inCode
                i += 1
                continue
            }
            if (ch == '|' && !inCode) {
                pipeIndices.add(i)
            }
            i += 1
        }
        if (pipeIndices.isEmpty()) return null

        var start = 0
        var end = trimmed.length
        var firstPipe = 0
        var lastPipe = pipeIndices.lastIndex

        if (pipeIndices[firstPipe] == 0) {
            start = 1
            firstPipe += 1
        }
        if (lastPipe >= firstPipe && pipeIndices[lastPipe] == trimmed.lastIndex) {
            end = trimmed.lastIndex
            lastPipe -= 1
        }

        val rawCells = mutableListOf<String>()
        var cursor = start
        for (p in firstPipe..lastPipe) {
            val idx = pipeIndices[p]
            rawCells.add(trimmed.substring(cursor, idx))
            cursor = idx + 1
        }
        rawCells.add(trimmed.substring(cursor, end))
        if (rawCells.isEmpty()) return null

        return rawCells.map { cell ->
            val out = StringBuilder(cell.length)
            var code = false
            var j = 0
            while (j < cell.length) {
                val ch = cell[j]
                if (ch == '`') {
                    code = !code
                    out.append(ch)
                    j += 1
                } else if (ch == '\\' && !code && j + 1 < cell.length && cell[j + 1] == '|') {
                    out.append('|')
                    j += 2
                } else {
                    out.append(ch)
                    j += 1
                }
            }
            out.toString().trim()
        }
    }

    private fun parseTableSeparator(line: String): List<TableAlignment>? {
        val cells = splitTableRow(line) ?: return null
        if (cells.isEmpty()) return null
        val alignments = mutableListOf<TableAlignment>()
        for (cell in cells) {
            if (!tableAlignCellRe.matches(cell)) return null
            val left = cell.startsWith(':')
            val right = cell.endsWith(':')
            alignments.add(
                when {
                    left && right -> TableAlignment.CENTER
                    right -> TableAlignment.RIGHT
                    else -> TableAlignment.LEFT
                }
            )
        }
        return alignments
    }

    private fun parseMarkdownDestination(text: String, openParenIdx: Int): Pair<String, Int>? {
        if (openParenIdx >= text.length || text[openParenIdx] != '(') return null
        var i = openParenIdx + 1
        while (i < text.length && (text[i] == ' ' || text[i] == '\t')) i += 1
        if (i >= text.length) return null

        val url: String
        if (text[i] == '<') {
            i += 1
            val start = i
            while (i < text.length && text[i] != '>' && text[i] != '\n') {
                i += if (text[i] == '\\' && i + 1 < text.length) 2 else 1
            }
            if (i >= text.length || text[i] != '>') return null
            url = text.substring(start, i).trim()
            i += 1
        } else {
            val start = i
            var depth = 0
            while (i < text.length) {
                val ch = text[i]
                if (ch == '\\' && i + 1 < text.length) {
                    i += 2
                    continue
                }
                if (ch == '(') {
                    depth += 1
                    i += 1
                    continue
                }
                if (ch == ')') {
                    if (depth == 0) break
                    depth -= 1
                    i += 1
                    continue
                }
                if (ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r') break
                i += 1
            }
            url = text.substring(start, i).trim()
        }

        if (url.isEmpty()) return null

        while (i < text.length && (text[i] == ' ' || text[i] == '\t')) i += 1
        if (i < text.length && (text[i] == '"' || text[i] == '\'' || text[i] == '(')) {
            val closeCh = if (text[i] == '(') ')' else text[i]
            i += 1
            while (i < text.length && text[i] != closeCh && text[i] != '\n') {
                i += if (text[i] == '\\' && i + 1 < text.length) 2 else 1
            }
            if (i >= text.length || text[i] != closeCh) return null
            i += 1
            while (i < text.length && (text[i] == ' ' || text[i] == '\t')) i += 1
        }

        if (i >= text.length || text[i] != ')') return null
        return url to (i + 1)
    }

    private data class ParsedMdImage(val alt: String, val url: String, val endIdx: Int)

    private fun parseMarkdownImageAt(text: String, bangIdx: Int): ParsedMdImage? {
        if (bangIdx + 1 >= text.length || text[bangIdx] != '!' || text[bangIdx + 1] != '[') return null
        var i = bangIdx + 2
        val alt = StringBuilder()
        var depth = 0
        while (i < text.length) {
            val ch = text[i]
            if (ch == '\\' && i + 1 < text.length) {
                alt.append(text[i + 1])
                i += 2
                continue
            }
            if (ch == '\n' && i + 1 < text.length && text[i + 1] == '\n') return null
            if (ch == '[') {
                depth += 1
                alt.append(ch)
                i += 1
                continue
            }
            if (ch == ']') {
                if (depth == 0) break
                depth -= 1
                alt.append(ch)
                i += 1
                continue
            }
            alt.append(ch)
            i += 1
        }
        if (i + 1 >= text.length || text[i] != ']' || text[i + 1] != '(') return null
        val (url, endIdx) = parseMarkdownDestination(text, i + 1) ?: return null
        if (!isRenderableImageUrl(url)) return null
        return ParsedMdImage(alt = alt.toString().trim(), url = url, endIdx = endIdx)
    }

    private fun splitTextAndImages(text: String): List<MessageSegment> {
        if (text.isEmpty() || !text.contains("![")) {
            return if (text.isNotBlank()) listOf(MessageSegment.Text(text)) else emptyList()
        }

        val out = mutableListOf<MessageSegment>()
        var textStart = 0

        fun flushTextUntil(endIdx: Int) {
            if (endIdx <= textStart) return
            val chunk = text.substring(textStart, endIdx).trim('\n')
            if (chunk.isNotBlank()) {
                out.add(MessageSegment.Text(chunk))
            }
        }

        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (ch == '\\' && i + 1 < text.length) {
                i += 2
                continue
            }
            if (ch == '`') {
                var tickCount = 1
                while (i + tickCount < text.length && text[i + tickCount] == '`') tickCount += 1
                val closer = "`".repeat(tickCount)
                val closeIdx = text.indexOf(closer, i + tickCount)
                i = if (closeIdx != -1) closeIdx + tickCount else i + tickCount
                continue
            }
            // Linked image: `[![alt](imgUrl)](linkUrl)`
            if (ch == '[' && i + 2 < text.length && text[i + 1] == '!' && text[i + 2] == '[') {
                val inner = parseMarkdownImageAt(text, i + 1)
                if (inner != null && inner.endIdx + 1 < text.length &&
                    text[inner.endIdx] == ']' && text[inner.endIdx + 1] == '('
                ) {
                    val outerDest = parseMarkdownDestination(text, inner.endIdx + 1)
                    if (outerDest != null) {
                        flushTextUntil(i)
                        val resolvedLink = resolveChatLinkUrl(outerDest.first)
                        out.add(MessageSegment.Image(alt = inner.alt, url = inner.url, linkUrl = resolvedLink))
                        i = outerDest.second
                        textStart = i
                        continue
                    }
                }
            }
            // Standalone image: `![alt](imgUrl)`
            if (ch == '!' && i + 1 < text.length && text[i + 1] == '[') {
                val parsed = parseMarkdownImageAt(text, i)
                if (parsed != null) {
                    flushTextUntil(i)
                    out.add(MessageSegment.Image(alt = parsed.alt, url = parsed.url))
                    i = parsed.endIdx
                    textStart = i
                    continue
                }
            }
            i += 1
        }
        flushTextUntil(text.length)
        return out
    }

    private fun splitTextAndTables(text: String): List<MessageSegment> {
        val normalized = if (text.indexOf('\r') >= 0) text.replace("\r\n", "\n").replace("\r", "\n") else text
        if (normalized.indexOf('|') < 0) {
            val trimmed = normalized.trim('\n')
            return if (trimmed.isNotBlank()) splitTextAndImages(trimmed) else emptyList()
        }
        val lines = normalized.split('\n')
        val out = mutableListOf<MessageSegment>()
        val textBuf = mutableListOf<String>()

        fun flushText() {
            val joined = textBuf.joinToString("\n").trim('\n')
            textBuf.clear()
            if (joined.isNotBlank()) {
                out.addAll(splitTextAndImages(joined))
            }
        }

        var i = 0
        while (i < lines.size) {
            if (i + 1 < lines.size) {
                val headers = splitTableRow(lines[i])
                val alignments = if (headers != null) parseTableSeparator(lines[i + 1]) else null
                if (headers != null && alignments != null && headers.size == alignments.size) {
                    flushText()
                    val colCount = headers.size
                    val rows = mutableListOf<List<String>>()
                    var j = i + 2
                    while (j < lines.size) {
                        val line = lines[j]
                        if (line.isBlank()) break
                        val cells = splitTableRow(line) ?: break
                        val normalizedRow = when {
                            cells.size == colCount -> cells
                            cells.size < colCount -> cells + List(colCount - cells.size) { "" }
                            else -> cells.subList(0, colCount)
                        }
                        rows.add(normalizedRow)
                        j += 1
                    }
                    out.add(MessageSegment.Table(headers = headers, alignments = alignments, rows = rows))
                    i = j
                    continue
                }
            }
            textBuf.add(lines[i])
            i += 1
        }
        flushText()
        return out
    }

    private fun splitDetailsAndTables(text: String): List<MessageSegment> {
        if (!text.contains("<details", ignoreCase = true)) {
            return splitTextAndTables(text)
        }
        val out = mutableListOf<MessageSegment>()
        var lastIdx = 0
        for (m in detailsBlockRe.findAll(text)) {
            if (m.range.first > lastIdx) {
                val before = text.substring(lastIdx, m.range.first).trim('\r', '\n')
                if (before.isNotBlank()) {
                    out.addAll(splitTextAndTables(before))
                }
            }
            val attrs = m.groups[1]?.value.orEmpty()
            val initiallyOpen = attrs.contains("open", ignoreCase = true)
            val rawSummary = m.groups[2]?.value.orEmpty()
                .replace(htmlTagStripRe, "")
                .trim()
                .ifEmpty { "Details" }
            val body = m.groups[3]?.value.orEmpty().trim('\r', '\n')
            out.add(
                MessageSegment.Details(
                    summary = rawSummary,
                    body = body,
                    initiallyOpen = initiallyOpen,
                )
            )
            lastIdx = m.range.last + 1
        }
        if (lastIdx < text.length) {
            val tail = text.substring(lastIdx).trim('\r', '\n')
            if (tail.isNotBlank()) {
                out.addAll(splitTextAndTables(tail))
            }
        }
        return out
    }

    /** Split message text into plain text, GFM tables, Markdown images, `<details>` blocks, and fenced code blocks. */
    fun parseMessageSegments(text: String): List<MessageSegment> {
        if (text.isEmpty()) return emptyList()
        if (!text.contains("```")) {
            val trimmed = text.trim('\r', '\n')
            val parsed = splitDetailsAndTables(trimmed)
            return if (parsed.isNotEmpty()) parsed else listOf(MessageSegment.Text(trimmed))
        }
        val out = mutableListOf<MessageSegment>()
        var lastIndex = 0
        for (match in codeFenceRe.findAll(text)) {
            if (match.range.first > lastIndex) {
                val plain = text.substring(lastIndex, match.range.first)
                if (plain.isNotBlank()) {
                    out.addAll(splitDetailsAndTables(plain.trim('\r', '\n')))
                }
            }
            val lang = match.groups[1]?.value?.trim() ?: ""
            val rawCode = match.groups[2]?.value ?: ""
            val code = rawCode.removeSuffix("\r\n").removeSuffix("\n")
            out.add(MessageSegment.CodeBlock(lang = lang, code = code))
            lastIndex = match.range.last + 1
        }
        if (lastIndex < text.length) {
            val tail = text.substring(lastIndex)
            if (tail.isNotBlank() || out.isEmpty()) {
                val trimmedTail = tail.trim('\r', '\n')
                val parsed = splitDetailsAndTables(trimmedTail)
                if (parsed.isNotEmpty()) {
                    out.addAll(parsed)
                } else if (out.isEmpty()) {
                    out.add(MessageSegment.Text(trimmedTail))
                }
            }
        }
        return out
    }

    // ---------------------------------------------------------------- Labels, Progress & Formatting

    fun formatEngineLabel(engine: String?): String = when (engine?.trim()?.lowercase(Locale.US)) {
        ChatEngines.GEMINI -> "Gemini"
        ChatEngines.KIRO -> "Kiro"
        ChatEngines.CODEX -> "Codex"
        ChatEngines.ASSISTANT -> "Assistant"
        else -> "Claude"
    }

    fun shortModelLabel(modelId: String?, label: String? = null): String {
        val rawLabel = label?.trim().orEmpty()
        val rawId = modelId?.trim()?.lowercase(Locale.US).orEmpty()

        if (rawLabel.isNotEmpty()) {
            geminiLabelRe.matchEntire(rawLabel)?.let { return it.groupValues[1].trim() }
            if (orchestratorLabelRe.containsMatchIn(rawLabel)) {
                val paren = parenCaptureRe.find(rawLabel)?.groupValues?.get(1)?.trim()
                return if (!paren.isNullOrEmpty()) "Orch $paren" else "Orch"
            }
            claudeLabelRe.matchEntire(rawLabel)?.let { return it.groupValues[1] }
            if (rawLabel.startsWith("Claude ", ignoreCase = true)) {
                return rawLabel.substring(7).trim()
            }
            if (rawLabel.equals("default", ignoreCase = true) || rawLabel.equals("auto", ignoreCase = true)) {
                return "Auto"
            }
            return rawLabel
        }

        if (rawId.isNotEmpty()) {
            if (rawId == "default" || rawId == "auto") return "Auto"
            val parts = rawId.split('-').filter { it.isNotEmpty() }
            if (parts.firstOrNull() == "claude" && parts.size >= 2) {
                return parts[1].replaceFirstChar { it.uppercaseChar() }
            }
            if (parts.firstOrNull() == "gemini" && parts.size >= 2) {
                return parts.last().replaceFirstChar { it.uppercaseChar() }
            }
            if (parts.firstOrNull() == "amazon" && parts.size >= 2) {
                return parts[1].replaceFirstChar { it.uppercaseChar() }
            }
            return rawId
        }
        return ""
    }

    fun shortEffortLabel(effort: String?): String {
        val v = effort?.trim()?.lowercase(Locale.US).orEmpty()
        if (v.isEmpty()) return ""
        return when (v) {
            "none" -> "Off"
            "minimal" -> "Min"
            "medium" -> "Med"
            "xhigh" -> "XHigh"
            "persistent" -> "Persist"
            else -> v.replaceFirstChar { it.uppercaseChar() }
        }
    }

    fun shortModeLabel(mode: String?): String = when (mode?.trim()?.lowercase(Locale.US).orEmpty()) {
        "" -> ""
        "vibe" -> "Vibe"
        "spec" -> "Spec"
        "quick-spec" -> "Quick spec"
        "bug-fix" -> "Bug fix"
        "plan" -> "Plan"
        "autonomous" -> "Auto"
        "semantic_reviewer" -> "Reviewer"
        else -> mode!!.trim().replace('-', ' ').replace('_', ' ').replaceFirstChar { it.uppercaseChar() }
    }

    fun formatComposerChipLabel(
        engine: String,
        modelId: String?,
        modelLabel: String?,
        effort: String?,
    ): String {
        val m = shortModelLabel(modelId, modelLabel).ifEmpty { formatEngineLabel(engine) }
        val e = shortEffortLabel(effort)
        return if (e.isNotEmpty()) "$m · $e" else m
    }

    fun formatAttachmentSize(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes.toDouble() / 1024.0
        if (kb < 1024.0) {
            return if (kb < 10.0) String.format(Locale.US, "%.1f KB", kb)
            else "${kb.roundToInt()} KB"
        }
        val mb = kb / 1024.0
        return if (mb < 10.0) String.format(Locale.US, "%.1f MB", mb)
        else "${mb.roundToInt()} MB"
    }

    fun formatProgressDuration(seconds: Double): String {
        val total = max(1, if (seconds.isFinite()) seconds.roundToInt() else 0)
        if (total < 60) return "${total}s"
        val mins = total / 60
        val secs = total % 60
        return if (secs == 0) "${mins}m" else "${mins}m ${secs}s"
    }

    fun formatProgressSummary(progress: ChatProgress?): String? {
        if (progress == null || progress.steps.isEmpty()) return null
        val dur = progress.durationS
        val hasDur = dur != null && dur.isFinite() && dur > 0.0
        val hasStructuredKinds = progress.toolCount != null ||
            progress.reasoningCount != null ||
            progress.steps.any { !it.kind.isNullOrBlank() }

        if (hasStructuredKinds) {
            val tools = progress.toolCount ?: progress.steps.count { it.isTool }
            val toolPart = if (tools > 0) "$tools ${if (tools == 1) "tool" else "tools"}" else null
            return when {
                hasDur && toolPart != null -> "Thought for ${formatProgressDuration(dur!!)} · $toolPart"
                hasDur -> "Thought for ${formatProgressDuration(dur!!)}"
                toolPart != null -> toolPart
                else -> {
                    val count = if ((progress.stepCount ?: 0) > 0) progress.stepCount!! else progress.steps.size
                    "$count ${if (count == 1) "step" else "steps"}"
                }
            }
        }

        val count = if ((progress.stepCount ?: 0) > 0) progress.stepCount!! else progress.steps.size
        val noun = if (count == 1) "step" else "steps"
        return if (hasDur) {
            "Worked for ${formatProgressDuration(dur!!)} · $count $noun"
        } else {
            "$count $noun"
        }
    }

    fun formatStepRelativeTime(stepEpochSec: Double, startedEpochSec: Double): String? {
        if (!stepEpochSec.isFinite() || !startedEpochSec.isFinite()) return null
        if (startedEpochSec <= 0.0 || stepEpochSec < startedEpochSec) return null
        val delta = (stepEpochSec - startedEpochSec).roundToInt().coerceAtLeast(0)
        return "+${if (delta == 0) "0s" else formatProgressDuration(delta.toDouble())}"
    }

    /**
     * Live work-log header while the agent is replying: its latest step, or a plain fallback until
     * the first step arrives. The server's generic busy text is never shown, only a wait on the user.
     */
    fun replyingLabel(progress: ChatProgress?, busyKind: String?, busyReason: String?): String {
        val waitingForInput = busyKind == ChatBusyKinds.WAITING_FOR_INPUT && !busyReason.isNullOrBlank()
        return if (waitingForInput && progress?.steps.isNullOrEmpty()) {
            busyReason.orEmpty()
        } else {
            currentProgressStepText(progress)
        }
    }

    /** Background-work card header while the chat only waits on [tasks] (kept in step with the server's `_waiting_label`). */
    fun backgroundWaitLabel(tasks: List<ChatBackgroundTask>): String {
        val kind = tasks.map { it.kind }.distinct().singleOrNull()
        if (tasks.size > 1) {
            val noun = when (kind) {
                ChatBackgroundTaskKinds.SUBAGENT -> "background agents"
                ChatBackgroundTaskKinds.TIMER -> "scheduled timers"
                else -> "background tasks"
            }
            return "Waiting on ${tasks.size} $noun"
        }
        return when (kind) {
            ChatBackgroundTaskKinds.SUBAGENT -> "Waiting on background agent"
            ChatBackgroundTaskKinds.COMMAND -> "Waiting on background command"
            ChatBackgroundTaskKinds.TIMER -> "Waiting on scheduled timer"
            else -> "Waiting on background task"
        }
    }

    /** Row title for a background task, falling back to a name for its kind. */
    fun backgroundTaskTitle(task: ChatBackgroundTask): String = task.title.ifBlank {
        when (task.kind) {
            ChatBackgroundTaskKinds.SUBAGENT -> "Background agent"
            ChatBackgroundTaskKinds.COMMAND -> "Background command"
            ChatBackgroundTaskKinds.TIMER -> "Scheduled timer"
            else -> "Background task"
        }
    }

    /**
     * Whether the live cursor may show. While the chat only waits on background work no reply is
     * being written, so a message still marked streaming must not keep a blinking dot.
     */
    fun showStreamingCursor(msg: ChatMessage, busyKind: String?): Boolean =
        msg.isStreaming && busyKind != ChatBusyKinds.WAITING_FOR_CHILDREN

    /**
     * Dim subtitle for a background agent row: its latest live step, or a status fallback.
     * The model badge is rendered separately, so it is not repeated here.
     */
    fun backgroundTaskSubtitle(task: ChatBackgroundTask): String? {
        val step = task.latestStep?.lineSequence()?.map { it.trim() }?.firstOrNull { it.isNotEmpty() }
        return when {
            task.status == "needs_input" -> step?.takeIf { it.startsWith("Waiting") } ?: "Needs your input"
            step != null -> step
            task.status == "waiting" -> "Waiting…"
            else -> null
        }
    }

    fun currentProgressStepText(progress: ChatProgress?): String {
        val last = progress?.steps?.lastOrNull()?.text?.trim()
        return if (!last.isNullOrEmpty()) last else "Thinking…"
    }

    /**
     * Parse an activity/tool status line into inline Markdown tokens while cleaning up
     * stray or server-truncated unclosed backticks (e.g. ``running `set -e; long cmd…``)
     * so raw backtick characters are never displayed in the live activity shimmer or timeline.
     */
    private fun closeTruncatedBacktickSpan(text: String): String {
        var i = 0
        while (i < text.length) {
            if (text[i] == '`') {
                val matched = matchCodeSpan(text, i)
                if (matched != null) {
                    i = matched.third
                    continue
                }
                var tickEnd = i
                while (tickEnd < text.length && text[tickEnd] == '`') tickEnd += 1
                val openTicks = text.substring(i, tickEnd)
                val remainder = text.substring(tickEnd)
                return if (remainder.isNotBlank()) {
                    val pad = if (remainder.endsWith('`')) " " else ""
                    text + pad + openTicks
                } else {
                    text.substring(0, i)
                }
            }
            i += 1
        }
        return text
    }

    fun parseActivityStepTokens(raw: String): List<InlineToken> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyList()
        val parsed = parseInlineTokens(closeTruncatedBacktickSpan(trimmed))
        val cleaned = mutableListOf<InlineToken>()

        fun appendTokens(tokens: List<InlineToken>) {
            for (tok in tokens) {
                when (tok) {
                    is InlineToken.Text -> {
                        val tickIdx = tok.text.indexOf('`')
                        if (tickIdx < 0) {
                            cleaned.add(tok)
                        } else {
                            val before = tok.text.substring(0, tickIdx)
                            val after = tok.text.substring(tickIdx + 1).replace("`", "").trim()
                            if (before.isNotEmpty()) {
                                cleaned.add(InlineToken.Text(before))
                            }
                            if (after.isNotEmpty()) {
                                cleaned.add(InlineToken.Code(after))
                            }
                        }
                    }

                    is InlineToken.Code -> {
                        val code = tok.code.trim()
                        if (code.isNotEmpty()) cleaned.add(InlineToken.Code(code))
                    }

                    is InlineToken.Bold -> cleaned.add(
                        InlineToken.Bold(parseActivityStepTokensChildren(tok.children)),
                    )

                    is InlineToken.Italic -> cleaned.add(
                        InlineToken.Italic(parseActivityStepTokensChildren(tok.children)),
                    )

                    is InlineToken.Strike -> cleaned.add(
                        InlineToken.Strike(parseActivityStepTokensChildren(tok.children)),
                    )

                    is InlineToken.Link -> {
                        // Flatten links in compact activity status lines to their readable label tokens
                        appendTokens(tok.children)
                    }
                }
            }
        }

        appendTokens(parsed)
        return cleaned
    }

    private fun parseActivityStepTokensChildren(children: List<InlineToken>): List<InlineToken> =
        children.flatMap { tok ->
            when (tok) {
                is InlineToken.Text -> {
                    val tickIdx = tok.text.indexOf('`')
                    if (tickIdx < 0) {
                        listOf(tok)
                    } else {
                        buildList {
                            val before = tok.text.substring(0, tickIdx)
                            val after = tok.text.substring(tickIdx + 1).replace("`", "").trim()
                            if (before.isNotEmpty()) add(InlineToken.Text(before))
                            if (after.isNotEmpty()) add(InlineToken.Code(after))
                        }
                    }
                }
                is InlineToken.Link -> parseActivityStepTokensChildren(tok.children)
                else -> listOf(tok)
            }
        }

    fun formatChatTime(epochSec: Double, nowMs: Long = System.currentTimeMillis()): String {
        if (!epochSec.isFinite() || epochSec <= 0.0) return ""
        val zone = ZoneId.systemDefault()
        val msgDt = Instant.ofEpochMilli((epochSec * 1000.0).toLong()).atZone(zone)
        val nowDt = Instant.ofEpochMilli(nowMs).atZone(zone)
        val sameDay = msgDt.year == nowDt.year && msgDt.dayOfYear == nowDt.dayOfYear
        val timeFmt = chatTimeFormatter.format(msgDt).lowercase(Locale.US)
        if (sameDay) return timeFmt
        val dateFmt = chatDateFormatter.format(msgDt)
        return "$dateFmt, $timeFmt"
    }

    private fun hasSendableContent(msg: ChatMessage): Boolean =
        msg.text.isNotBlank() || !msg.attachments.isNullOrEmpty() || !msg.jobAttachments.isNullOrEmpty()

    /**
     * Finds the preceding user message that corresponds to the message at [index]
     * (typically an assistant error bubble) so it can be retried with one tap.
     * Stops at system conversation boundaries.
     */
    fun findPrecedingUserMessage(messages: List<ChatMessage>, index: Int): ChatMessage? {
        if (index <= 0 || index >= messages.size) return null
        val target = messages[index]
        if (target.replyDeleted) return null
        val replyTo = target.replyToLegacyId()
        if (!replyTo.isNullOrEmpty()) {
            for (i in index - 1 downTo 0) {
                val m = messages[i]
                if (m.role == ChatRoles.USER && (m.id == replyTo || m.clientId == replyTo) && hasSendableContent(m)) {
                    return m
                }
            }
        }
        for (i in index - 1 downTo 0) {
            val m = messages[i]
            if (m.role == ChatRoles.SYSTEM) return null
            if (m.role == ChatRoles.USER && hasSendableContent(m)) {
                return m
            }
        }
        return null
    }

    fun formatMessagePreview(msg: ChatMessage): String {
        val body = msg.text.trim()
        if (body.isNotEmpty()) {
            val cleaned = MarkdownStripper.stripToSingleLine(body)
            return if (cleaned.isNotEmpty()) cleaned else whitespaceRe.replace(body, " ")
        }
        if (msg.status == ChatStatuses.ERROR && !msg.error.isNullOrBlank()) {
            return whitespaceRe.replace(msg.error.trim(), " ")
        }
        val atts = msg.attachments.orEmpty()
        if (atts.size == 1) {
            return atts[0].name.ifBlank {
                when {
                    atts[0].isImage -> "Photo"
                    atts[0].isVideo -> "Video"
                    else -> "Attachment"
                }
            }
        }
        if (atts.size > 1) {
            return "${atts.size} attachments"
        }
        val jobs = msg.jobAttachments.orEmpty()
        if (jobs.size == 1) {
            val j = jobs[0]
            return listOf(j.company.trim(), j.title.trim())
                .filter { it.isNotEmpty() }
                .joinToString(" · ")
                .ifEmpty { "Job #${j.jobId}" }
        }
        if (jobs.size > 1) {
            return "${jobs.size} jobs"
        }
        return ""
    }

    fun buildReplyRef(msg: ChatMessage, maxLen: Int = 240): ChatReplyRef {
        var snippet = formatMessagePreview(msg)
        if (snippet.isEmpty()) {
            val atts = msg.attachments.orEmpty()
            val jobs = msg.jobAttachments.orEmpty()
            snippet = when {
                atts.size == 1 -> when {
                    atts[0].isImage -> "[image]"
                    atts[0].isVideo -> "[video]"
                    else -> "[file]"
                }
                atts.size > 1 -> "[${atts.size} attachments]"
                jobs.size == 1 -> "[job]"
                jobs.size > 1 -> "[${jobs.size} jobs]"
                else -> ""
            }
        }
        if (snippet.length > maxLen) {
            snippet = snippet.substring(0, maxLen - 1) + "…"
        }
        return ChatReplyRef(
            id = msg.id,
            role = msg.role,
            engine = msg.engine,
            text = snippet,
        )
    }

    fun replySenderLabel(role: String, engine: String? = null): String = when (role) {
        ChatRoles.USER -> "You"
        ChatRoles.SYSTEM -> "System"
        else -> formatEngineLabel(engine)
    }

    fun replySenderLabel(ref: ChatReplyRef): String = replySenderLabel(ref.role, ref.engine)

    fun isReplyableMessage(msg: ChatMessage): Boolean {
        if (msg.role == ChatRoles.SYSTEM) return false
        if (msg.status == ChatStatuses.PENDING || msg.optimistic) return false
        return msg.role == ChatRoles.USER ||
            msg.status == ChatStatuses.ERROR ||
            msg.text.isNotBlank() ||
            !msg.attachments.isNullOrEmpty() ||
            !msg.jobAttachments.isNullOrEmpty()
    }

    fun shouldCaptureSwipeReply(dx: Float, dy: Float): Boolean {
        if (!dx.isFinite() || !dy.isFinite()) return false
        return dx > SWIPE_REPLY_ACTIVATION_DX && dx > abs(dy) * SWIPE_REPLY_DIRECTION_RATIO
    }

    fun computeSwipeReplyOffset(dx: Float): Float {
        if (!dx.isFinite() || dx <= 0f) return 0f
        if (dx <= SWIPE_REPLY_THRESHOLD) return dx
        val excess = dx - SWIPE_REPLY_THRESHOLD
        val headroom = SWIPE_REPLY_MAX_DRAG - SWIPE_REPLY_THRESHOLD
        return (SWIPE_REPLY_THRESHOLD + headroom * (1.0 - exp(-excess / 48.0))).toFloat()
    }

    private fun findSingleNewlineInsertion(
        prevText: String,
        nextText: String,
        prevSelectionStart: Int?,
        prevSelectionEnd: Int?,
    ): Pair<Int, Int>? {
        if (prevSelectionStart != null && prevSelectionEnd != null) {
            val start = min(prevSelectionStart, prevSelectionEnd).coerceIn(0, prevText.length)
            val end = max(prevSelectionStart, prevSelectionEnd).coerceIn(0, prevText.length)
            if (nextText.length == prevText.length - (end - start) + 1 &&
                nextText == prevText.substring(0, start) + "\n" + prevText.substring(end)
            ) {
                return start to end
            }
        }

        if (nextText.length != prevText.length + 1) return null
        var prefixLen = 0
        while (prefixLen < prevText.length && prevText[prefixLen] == nextText[prefixLen]) {
            prefixLen += 1
        }
        var suffixLen = 0
        val maxSuffix = prevText.length - prefixLen
        while (suffixLen < maxSuffix &&
            prevText[prevText.lastIndex - suffixLen] == nextText[nextText.lastIndex - suffixLen]
        ) {
            suffixLen += 1
        }
        if (prefixLen + suffixLen != prevText.length) return null
        if (nextText[prefixLen] != '\n') return null
        return prefixLen to prefixLen
    }

    /**
     * Fast-path O(1) check used by `InputTransformation` to immediately skip normal typing,
     * swipe/glide typing, autocorrect replacements, and deletions without allocating strings
     * or touching the IME composing buffer.
     */
    fun isLikelyNewlineInsertion(
        changeCount: Int,
        insertedStart: Int,
        insertedEnd: Int,
        buffer: CharSequence,
    ): Boolean {
        if (changeCount != 1) return false
        val start = min(insertedStart, insertedEnd)
        val end = max(insertedStart, insertedEnd)
        if (end <= start || end > buffer.length) return false
        return buffer[end - 1] == '\n'
    }

    /**
     * Computes the smallest `[start, end)` span in [current] that needs to be replaced with
     * `replacement` to produce [target], or `null` when both strings are already identical.
     */
    fun computeMinimalTextDiff(current: String, target: String): MinimalTextDiff? {
        if (current == target) return null
        val minLen = min(current.length, target.length)
        var prefix = 0
        while (prefix < minLen && current[prefix] == target[prefix]) {
            prefix += 1
        }
        var suffix = 0
        val maxSuffix = minLen - prefix
        while (suffix < maxSuffix &&
            current[current.length - 1 - suffix] == target[target.length - 1 - suffix]
        ) {
            suffix += 1
        }
        return MinimalTextDiff(
            start = prefix,
            end = current.length - suffix,
            replacement = target.substring(prefix, target.length - suffix),
        )
    }

    /**
     * Smart list continuation & double-Enter disengage for the chat composer.
     * Triggers ONLY when a single newline (`\n`) is inserted.
     */
    fun applyChatListAutoFormat(
        prevText: String,
        nextText: String,
        prevSelectionStart: Int? = null,
        prevSelectionEnd: Int? = null,
    ): ChatListAutoFormatResult {
        val insertion = findSingleNewlineInsertion(prevText, nextText, prevSelectionStart, prevSelectionEnd)
            ?: return ChatListAutoFormatResult(nextText, nextText.length, nextText.length, changed = false)

        val (insertPos, afterPos) = insertion
        val lineStart = if (insertPos == 0) 0 else prevText.lastIndexOf('\n', insertPos - 1) + 1
        val nextNewline = prevText.indexOf('\n', afterPos)
        val lineEnd = if (nextNewline == -1) prevText.length else nextNewline

        val lineBeforeCursor = prevText.substring(lineStart, insertPos)
        val lineAfterCursor = prevText.substring(afterPos, lineEnd)

        var nextMarker: String? = null
        var contentBefore = ""

        val orderedMatch = orderedListRe.matchEntire(lineBeforeCursor)
        if (orderedMatch != null) {
            val indent = orderedMatch.groupValues[1]
            val numStr = orderedMatch.groupValues[2]
            val delim = orderedMatch.groupValues[3]
            val content = orderedMatch.groupValues[4]
            val num = numStr.toLongOrNull()
            if (num != null && numStr.length <= 9) {
                nextMarker = "$indent${num + 1}$delim "
                contentBefore = content
            }
        } else {
            val bulletMatch = bulletListRe.matchEntire(lineBeforeCursor)
            if (bulletMatch != null) {
                val indent = bulletMatch.groupValues[1]
                val bullet = bulletMatch.groupValues[2]
                val content = bulletMatch.groupValues[3]
                nextMarker = "$indent$bullet "
                contentBefore = content
            }
        }

        if (nextMarker == null) {
            val cursor = insertPos + 1
            return ChatListAutoFormatResult(nextText, cursor, cursor, changed = false)
        }

        // Double-Enter disengage when line only holds the marker.
        if (contentBefore.isBlank() && lineAfterCursor.isBlank()) {
            val beforeLine = prevText.substring(0, lineStart)
            val afterLine = prevText.substring(lineEnd)
            val formatted = beforeLine + afterLine
            val cursor = beforeLine.length
            return ChatListAutoFormatResult(formatted, cursor, cursor, changed = true)
        }

        val isMidLineSplit = contentBefore.isNotBlank() && lineAfterCursor.isNotBlank()
        val rawPrefix = prevText.substring(0, insertPos)
        val prefix = if (isMidLineSplit) rawPrefix.trimEnd(' ', '\t') else rawPrefix
        val suffix = prevText.substring(afterPos).trimStart(' ', '\t')
        val inserted = "\n$nextMarker"
        val formatted = prefix + inserted + suffix
        val cursor = prefix.length + inserted.length
        return ChatListAutoFormatResult(formatted, cursor, cursor, changed = true)
    }

    /**
     * Groups the flat chronological chat timeline into conversation sessions split by
     * `system` boundary rows ("New conversation"), ordered newest-first for the two-pane
     * DeX/desktop history sidebar.
     */
    fun extractChatSessions(messages: List<ChatMessage>): List<ChatSessionSummary> {
        if (messages.isEmpty()) return emptyList()

        data class Bucket(
            val id: String,
            val firstListIndex: Int,
            var lastListIndex: Int,
            val items: MutableList<ChatMessage>,
            val boundaryTimestamp: Double,
            val boundaryEngine: String,
        )

        val buckets = mutableListOf<Bucket>()
        var current: Bucket? = null

        messages.forEachIndexed { idx, msg ->
            if (msg.isSystem) {
                current = Bucket(
                    id = "session_${msg.id}",
                    firstListIndex = idx,
                    lastListIndex = idx,
                    items = mutableListOf(),
                    boundaryTimestamp = msg.createdAt,
                    boundaryEngine = msg.engine,
                ).also { buckets.add(it) }
            } else {
                val target = current ?: Bucket(
                    id = "session_initial_${msg.id}",
                    firstListIndex = idx,
                    lastListIndex = idx,
                    items = mutableListOf(),
                    boundaryTimestamp = msg.createdAt,
                    boundaryEngine = msg.engine,
                ).also {
                    buckets.add(it)
                    current = it
                }
                target.lastListIndex = idx
                if (!msg.isPending) {
                    target.items.add(msg)
                }
            }
        }

        if (buckets.isEmpty()) return emptyList()
        val lastBucketIdx = buckets.lastIndex

        return buckets.mapIndexed { bIdx, b ->
            val isCurrent = bIdx == lastBucketIdx
            val firstUser = b.items.firstOrNull { it.isUser }
            val latest = b.items.lastOrNull()
            val rawTitle = firstUser?.let { formatMessagePreview(it) }.orEmpty()
                .ifBlank { latest?.let { formatMessagePreview(it) }.orEmpty() }
                .ifBlank { if (isCurrent) "Current conversation" else "Conversation" }
            val preview = latest
                ?.takeIf { it.id != firstUser?.id }
                ?.let { formatMessagePreview(it) }
                .orEmpty()
            val lastTs = latest?.createdAt?.takeIf { it > 0.0 } ?: b.boundaryTimestamp
            val engine = latest?.engine?.takeIf { it.isNotBlank() } ?: b.boundaryEngine
            ChatSessionSummary(
                id = b.id,
                firstListIndex = b.firstListIndex,
                lastListIndex = b.lastListIndex,
                title = rawTitle,
                preview = preview,
                messageCount = b.items.size,
                lastTimestamp = lastTs,
                engine = ChatEngines.normalize(engine),
                isCurrent = isCurrent,
            )
        }.reversed()
    }

    // ---------------------------------------------------------------- In-Chat Full-Text Search

    /**
     * Finds all non-overlapping case-insensitive occurrences of [query] within [text].
     */
    fun findSearchMatchRanges(text: String, query: String): List<IntRange> {
        val needle = query.trim()
        if (needle.isEmpty() || text.isEmpty()) return emptyList()
        val out = mutableListOf<IntRange>()
        var cursor = 0
        while (cursor <= text.length - needle.length) {
            val found = text.indexOf(needle, startIndex = cursor, ignoreCase = true)
            if (found < 0) break
            out.add(found until (found + needle.length))
            cursor = found + needle.length
        }
        return out
    }

    /**
     * Finds all matching loaded messages (excluding system boundaries and pending placeholders)
     * in chronological order.
     */
    fun findLocalSearchHits(messages: List<ChatMessage>, query: String): List<ChatSearchHit> {
        val needle = query.trim()
        if (needle.isEmpty()) return emptyList()
        val hits = mutableListOf<ChatSearchHit>()
        for (msg in messages) {
            if (msg.isSystem || msg.isPending) continue
            var count = 0
            if (msg.text.isNotEmpty()) {
                count += findSearchMatchRanges(msg.text, needle).size
            }
            if (!msg.error.isNullOrEmpty()) {
                count += findSearchMatchRanges(msg.error, needle).size
            }
            val atts = msg.attachments
            if (!atts.isNullOrEmpty()) {
                for (att in atts) {
                    if (att.name.isNotEmpty()) {
                        count += findSearchMatchRanges(att.name, needle).size
                    }
                }
            }
            val jobAtts = msg.jobAttachments
            if (!jobAtts.isNullOrEmpty()) {
                for (job in jobAtts) {
                    if (job.company.isNotEmpty()) {
                        count += findSearchMatchRanges(job.company, needle).size
                    }
                    if (job.title.isNotEmpty()) {
                        count += findSearchMatchRanges(job.title, needle).size
                    }
                    if (job.location.isNotEmpty()) {
                        count += findSearchMatchRanges(job.location, needle).size
                    }
                }
            }
            if (count > 0) {
                hits.add(
                    ChatSearchHit(
                        messageId = msg.id,
                        createdAt = msg.createdAt,
                        matchCount = count,
                        loadedLocally = true,
                    )
                )
            }
        }
        return hits
    }

    /**
     * Merges local search hits with older server search matches, deduplicating by message ID
     * and preserving chronological order.
     */
    fun mergeSearchHits(
        localHits: List<ChatSearchHit>,
        serverMatches: List<ChatSearchMatchItem>,
        loadedMessageIds: Set<String>,
    ): List<ChatSearchHit> {
        val byId = LinkedHashMap<String, ChatSearchHit>(localHits.size + serverMatches.size)
        for (srv in serverMatches) {
            if (srv.id.isBlank()) continue
            byId[srv.id] = ChatSearchHit(
                messageId = srv.id,
                createdAt = srv.createdAt,
                matchCount = max(1, srv.matchCount),
                loadedLocally = srv.id in loadedMessageIds,
            )
        }
        for (loc in localHits) {
            byId[loc.messageId] = loc.copy(loadedLocally = true)
        }
        return byId.values.sortedBy { it.createdAt }
    }

    /** Steps a search match index by [delta] (+1 newer, -1 older) with wrap-around. */
    fun stepSearchIndex(currentIndex: Int, total: Int, delta: Int): Int {
        if (total <= 0) return -1
        if (currentIndex !in 0 until total) {
            return if (delta < 0) total - 1 else 0
        }
        return ((currentIndex + delta) % total + total) % total
    }

    /** Extract user prompts in chronological order for the Turn-Jump Minimap. */
    fun extractTurnJumpItems(listItems: List<ChatMessage>): List<TurnJumpItem> {
        if (listItems.isEmpty()) return emptyList()
        val out = mutableListOf<TurnJumpItem>()
        var turnNum = 0
        listItems.forEachIndexed { idx, msg ->
            if (msg.isUser && !msg.isSystem && !msg.isPending) {
                turnNum += 1
                out.add(
                    TurnJumpItem(
                        turnNumber = turnNum,
                        messageId = msg.id,
                        listIndex = idx,
                        preview = formatMessagePreview(msg),
                        createdAt = msg.createdAt,
                    )
                )
            }
        }
        return out
    }
}

@Immutable
data class ChatSessionSummary(
    val id: String,
    val firstListIndex: Int,
    val lastListIndex: Int,
    val title: String,
    val preview: String,
    val messageCount: Int,
    val lastTimestamp: Double,
    val engine: String,
    val isCurrent: Boolean,
)
