package com.neekhar.pccontrol.feature.chat

import android.util.Base64
import com.neekhar.pccontrol.core.network.ApiResult
import com.neekhar.pccontrol.core.network.ApiTransport
import com.neekhar.pccontrol.core.network.PcApiClient
import com.neekhar.pccontrol.core.storage.LocalCache
import com.neekhar.pccontrol.feature.agent.AgentUsageResponse
import com.neekhar.pccontrol.feature.agent.UsageSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min

class ChatApiException(
    val statusCode: Int,
    override val message: String,
    val rawBody: String? = null,
) : IOException(message)

sealed interface ChatEventStreamItem {
    data class ConnectionChanged(val connected: Boolean) : ChatEventStreamItem
    data class Event(val event: ChatSseEvent) : ChatEventStreamItem
}

/**
 * Data layer for PC Control Agent Chat (`/pc/api/chat/...`).
 * Handles HTTP requests, SSE live streaming with exponential backoff, attachment uploads,
 * SSRF-safe OG link previews (with bounded TTL LRU cache), model/effort sync, and [LocalCache].
 */
class ChatRepository(
    private val apiClient: PcApiClient,
    private val localCache: LocalCache? = null,
    private val clockMs: () -> Long = System::currentTimeMillis,
    /** Member id whose chat this is, or empty for the admin chat. Keeps the on-device history apart. */
    cacheScope: String = "",
    private val cacheDir: File? = null,
) {
    private val cacheKeySuffix = if (cacheScope.isEmpty()) "" else ":member:$cacheScope"
    private val chatStateCacheKey = CHAT_STATE_CACHE_KEY + cacheKeySuffix
    private val pendingInputsCacheKey = PENDING_INPUTS_CACHE_KEY + cacheKeySuffix
    private val seenRecentKey = "chat:threads_seen" + cacheKeySuffix
    private val lastSeenMsgIdCacheKey = LAST_SEEN_MSG_ID_CACHE_KEY + cacheKeySuffix

    private val json: Json get() = apiClient.json
    private val baseHttpClient: OkHttpClient get() = apiClient.okHttpClient

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val cacheLock = Any()

    private val _backgroundSyncEvents = MutableSharedFlow<ChatBackgroundSyncEvent>(extraBufferCapacity = 32)
    val backgroundSyncEvents: SharedFlow<ChatBackgroundSyncEvent> = _backgroundSyncEvents.asSharedFlow()

    @Volatile
    private var latestBackgroundSnapshot: ChatBackgroundSyncSnapshot? = null

    private data class CachedPreview(
        val preview: LinkPreview?,
        val expiresAtMs: Long,
    )

    private val previewLock = Any()
    private val previewCache = object : LinkedHashMap<String, CachedPreview>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedPreview>?): Boolean =
            size > LINK_PREVIEW_MAX_ENTRIES
    }
    private val previewInFlight = ConcurrentHashMap<String, Boolean>()

    private data class CachedThreadPeek(
        val peek: T3ThreadPeekResponse?,
        val expiresAtMs: Long,
    )

    private val peekLock = Any()
    private val peekCache = object : LinkedHashMap<String, CachedThreadPeek>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedThreadPeek>?): Boolean =
            size > T3_PEEK_MAX_ENTRIES
    }
    private val peekInFlight = ConcurrentHashMap<String, Boolean>()

    // ---------------------------------------------------------------- Target resolution

    val activeTransport: StateFlow<ApiTransport>
        get() = apiClient.activeTransport

    /**
     * Resolves an attachment or inline image URL against the active API target, attaching
     * Cloudflare auth headers ONLY when the resolved URL belongs to `apiUrl`.
     */
    fun resolveAttachmentSource(url: String): ChatAttachmentSource {
        val (uri, headers) = apiClient.resolveAuthenticatedImage(url)
        return ChatAttachmentSource(uri = uri, headers = headers)
    }

    /**
     * Resolves a `/pc/api/...` attachment explicitly against the Cloudflare public API origin
     * for transparent Tailscale -> Cloudflare streaming/download failover.
     */
    fun resolveCloudflareAttachmentSource(url: String): ChatAttachmentSource? {
        val (uri, headers) = apiClient.resolveCloudflareAttachment(url) ?: return null
        return ChatAttachmentSource(uri = uri, headers = headers)
    }

    /** Evicts stale pooled sockets and notifies transport manager after a Tailscale streaming error. */
    fun reportTailscaleStreamingFailure() {
        apiClient.evictIdleConnections()
        apiClient.reportTailscaleFailure()
    }

    // ---------------------------------------------------------------- LocalCache persistence

    fun loadCachedChatState(): ChatCacheState? = synchronized(cacheLock) {
        localCache?.get<ChatCacheState>(chatStateCacheKey)
    }

    // Called on IO for HTTP, live events and push hydration. Keep tombstones with the
    // per-account cache so a delayed write or notification cannot restore a deleted message.
    private fun applyDeletions(ids: Set<String>, attachmentIds: Set<String>) {
        if (ids.isEmpty() && attachmentIds.isEmpty()) return
        synchronized(cacheLock) {
            val cached = loadCachedChatState() ?: ChatCacheState()
            if (!cached.deletedIds.containsAll(ids)) {
                val deleted = cached.deletedIds + ids
                localCache?.put(chatStateCacheKey, cached.copy(
                    messages = ChatLogic.withoutDeleted(cached.messages, deleted),
                    deletedIds = deleted,
                ))
            }
            // The server checks references across all pages, including unloaded messages.
            cacheDir?.let { root ->
                for (id in attachmentIds) {
                    if (!UPLOAD_ID.matches(id) || id in purgedUploads) continue
                    val folder = File(File(root, ChatFileFormat.CACHE_DIR), id)
                    if (!folder.exists() || folder.deleteRecursively()) purgedUploads.add(id)
                }
            }
        }
    }

    private val purgedUploads = mutableSetOf<String>()

    fun saveCachedChatState(messages: List<ChatMessage>, engine: String, hasMore: Boolean) {
        val cache = localCache ?: return
        val clean = messages.filterNot { it.optimistic || it.isStreaming }.takeLast(MAX_CACHED_MESSAGES)
        synchronized(cacheLock) {
            val deleted = loadCachedChatState()?.deletedIds.orEmpty()
            cache.put(
                chatStateCacheKey,
                ChatCacheState(
                    messages = ChatLogic.withoutDeleted(clean, deleted),
                    engine = engine, hasMore = hasMore, deletedIds = deleted,
                ),
            )
        }
    }

    suspend fun saveCachedChatStateAsync(messages: List<ChatMessage>, engine: String, hasMore: Boolean) {
        if (localCache == null) return
        withContext(Dispatchers.IO) {
            saveCachedChatState(messages, engine, hasMore)
        }
    }

    fun loadCachedPendingInputs(maxAgeMs: Long = PENDING_INPUTS_CACHE_MAX_AGE_MS): PendingInputsSnapshot? {
        val cached = localCache?.get<ChatPendingInputsCache>(pendingInputsCacheKey, maxAgeMs = maxAgeMs)
            ?: return null
        return PendingInputsSnapshot(
            inputs = PendingInputParser.parseAll(cached.pendingInputs),
            backgroundTasks = cached.backgroundTasks.filter {
                it.title.isNotBlank() || !it.threadId.isNullOrBlank()
            },
        )
    }

    fun saveCachedPendingInputs(
        rawInputs: List<JsonObject>,
        backgroundTasks: List<ChatBackgroundTask>,
    ) {
        val cache = localCache ?: return
        if (rawInputs.isEmpty() && backgroundTasks.isEmpty()) {
            cache.remove(pendingInputsCacheKey)
        } else {
            cache.put(
                pendingInputsCacheKey,
                ChatPendingInputsCache(
                    pendingInputs = rawInputs,
                    backgroundTasks = backgroundTasks,
                ),
            )
        }
    }

    fun freshBackgroundSnapshot(maxAgeMs: Long = BACKGROUND_SNAPSHOT_MAX_AGE_MS): ChatBackgroundSyncSnapshot? {
        val snap = latestBackgroundSnapshot ?: return null
        val age = clockMs() - snap.syncedAtMs
        return if (age in 0L..maxAgeMs) snap else null
    }

    /**
     * Stage A of FCM instant hydration (synchronous, zero network wait):
     * Immediately seeds/upserts the incoming push message (`pushSeeded = true`) into both
     * [LocalCache] (memory + disk) and [backgroundSyncEvents] so tapping the notification even
     * 100 ms later renders the reply at frame 0 before the network prefetch completes.
     *
     * Never downgrades an already-authoritative message with the same server ID.
     */
    fun seedFromPush(payload: ChatPushPayload): ChatMessage? {
        if (payload.isOtaTrigger || payload.isPendingInput) return null
        val nowMs = clockMs()
        val seed = synchronized(cacheLock) {
            val cached = localCache?.get<ChatCacheState>(chatStateCacheKey)
            val existingMessages = cached?.messages.orEmpty()
            val maxExistingTs = existingMessages.maxOfOrNull { it.createdAt } ?: 0.0
            val fallbackTs = maxOf(nowMs / 1000.0, maxExistingTs + 0.001)
            val candidate = payload.toSeedMessage(fallbackCreatedAtSec = fallbackTs) ?: return@synchronized null

            val deleted = cached?.deletedIds.orEmpty()
            val safeSeed = ChatLogic.withoutDeleted(listOf(candidate), deleted).firstOrNull() ?: return@synchronized null
            val merged = ChatLogic.upsertPushSeedMessage(existingMessages, safeSeed)
            val nextEngine = if (candidate.isAssistant) {
                ChatEngines.normalize(candidate.engine)
            } else {
                ChatEngines.normalize(cached?.engine)
            }
            val nextHasMore = cached?.hasMore ?: false
            val clean = merged.filterNot { it.optimistic || it.isStreaming }.takeLast(MAX_CACHED_MESSAGES)
            localCache?.put(
                chatStateCacheKey,
                ChatCacheState(messages = clean, engine = nextEngine, hasMore = nextHasMore, deletedIds = deleted),
            )

            val prev = latestBackgroundSnapshot
            val nextRunning = payload.running ?: prev?.running ?: false
            latestBackgroundSnapshot = ChatBackgroundSyncSnapshot(
                engine = nextEngine,
                running = nextRunning,
                busyKind = if (nextRunning) prev?.busyKind else null,
                busyReason = if (nextRunning) prev?.busyReason else null,
                busySince = if (nextRunning) prev?.busySince else null,
                backgroundTasks = if (nextRunning) prev?.backgroundTasks.orEmpty() else emptyList(),
                activeProgress = if (nextRunning) prev?.activeProgress else null,
                queuedIds = if (nextRunning) prev?.queuedIds.orEmpty() else emptySet(),
                pendingInputs = prev?.pendingInputs,
                syncedAtMs = nowMs,
            )
            safeSeed
        } ?: return null
        _backgroundSyncEvents.tryEmit(
            ChatBackgroundSyncEvent.PushSeed(
                message = seed,
                running = payload.running,
                syncedAtMs = nowMs,
            ),
        )
        return seed
    }

    /**
     * Stage C of FCM instant hydration (fast bounded background sync):
     * Fetches the authoritative chat delta (or tail) from `/pc/api/chat/messages` — and
     * `/pc/api/chat/pending-input` when relevant — merges into [LocalCache] (replacing any
     * `pushSeeded` message in-place by exact ID), and emits into [backgroundSyncEvents] so any
     * live [ChatViewModel] updates while backgrounded.
     */
    suspend fun syncFromPush(
        payload: ChatPushPayload? = null,
        timeoutMs: Long = PUSH_PREFETCH_TIMEOUT_MS,
        firstTailscaleTimeoutMs: Long? = PUSH_PREFETCH_TAILSCALE_TIMEOUT_MS,
    ): ChatBackgroundSyncEvent.AuthoritativeSync? {
        if (payload?.isOtaTrigger == true) return null
        return try {
            val afterId = loadCachedChatState()?.messages?.let { ChatLogic.latestAuthoritativeMessageId(it) }
            val wantPendingUpfront = payload?.isPendingInput == true
            val (messagesRes, initialPending) = coroutineScope {
                val msgDef = async {
                    runCatching {
                        fetchMessages(
                            before = null,
                            limit = 50,
                            after = afterId,
                            compact = afterId == null,
                            timeoutMs = timeoutMs,
                            firstTailscaleTimeoutMs = firstTailscaleTimeoutMs,
                        )
                    }.getOrNull()
                }
                val pendingDef = if (wantPendingUpfront) {
                    async {
                        runCatching {
                            fetchPendingInputs(
                                timeoutMs = timeoutMs,
                                firstTailscaleTimeoutMs = firstTailscaleTimeoutMs,
                            )
                        }.getOrNull()
                    }
                } else {
                    null
                }
                msgDef.await() to pendingDef?.await()
            }

            if (messagesRes == null) {
                if (initialPending != null) {
                    val nowMs = clockMs()
                    val prev = latestBackgroundSnapshot
                    latestBackgroundSnapshot = (prev ?: ChatBackgroundSyncSnapshot(
                        engine = loadCachedChatState()?.engine ?: ChatEngines.CLAUDE,
                        running = false,
                    )).copy(
                        pendingInputs = initialPending.inputs,
                        backgroundTasks = if (prev?.running == true) initialPending.backgroundTasks else prev?.backgroundTasks.orEmpty(),
                        syncedAtMs = nowMs,
                    )
                    _backgroundSyncEvents.tryEmit(
                        ChatBackgroundSyncEvent.PendingInputsSync(
                            pendingInputs = initialPending,
                            syncedAtMs = nowMs,
                        ),
                    )
                }
                return null
            }

            val pendingSnap = initialPending ?: if (messagesRes.busyKind == ChatBusyKinds.WAITING_FOR_INPUT) {
                runCatching {
                    fetchPendingInputs(
                        timeoutMs = timeoutMs,
                        firstTailscaleTimeoutMs = firstTailscaleTimeoutMs,
                    )
                }.getOrNull()
            } else {
                null
            }

            applyAuthoritativeBackgroundSync(messagesRes, pendingSnap)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Merges an authoritative [ChatMessagesResponse] (and optional [PendingInputsSnapshot]) into
     * [LocalCache] and emits [ChatBackgroundSyncEvent.AuthoritativeSync] process-wide.
     */
    internal fun applyAuthoritativeBackgroundSync(
        response: ChatMessagesResponse,
        pendingInputs: PendingInputsSnapshot? = null,
    ): ChatBackgroundSyncEvent.AuthoritativeSync {
        val nowMs = clockMs()
        synchronized(cacheLock) {
            applyDeletions(response.deletedIds, response.deletedAttachmentIds)
            val cached = localCache?.get<ChatCacheState>(chatStateCacheKey)
            val currentMessages = cached?.messages.orEmpty()
            val merged = if (response.delta && response.afterFound == true) {
                ChatLogic.mergeDeltaMessages(currentMessages, response.messages)
            } else {
                ChatLogic.mergeChatMessages(currentMessages, response.messages)
            }
            val cleaned = merged.filterNot { it.optimistic || it.isStreaming }.takeLast(MAX_CACHED_MESSAGES)
            val nextEngine = ChatEngines.normalize(response.engine)
            val nextHasMore = if (response.delta && response.afterFound == true) {
                (cached?.hasMore == true) || response.hasMore
            } else {
                response.hasMore
            }
            localCache?.put(
                chatStateCacheKey,
                ChatCacheState(
                    messages = ChatLogic.withReactions(
                        ChatLogic.withoutDeleted(cleaned, cached?.deletedIds.orEmpty()),
                        response.messageReactions,
                    ),
                    deletedIds = cached?.deletedIds.orEmpty(),
                    engine = nextEngine,
                    hasMore = nextHasMore,
                ),
            )
            val prev = latestBackgroundSnapshot
            val resolvedBg = when {
                !response.running -> emptyList()
                pendingInputs != null -> pendingInputs.backgroundTasks
                else -> response.backgroundTasks
            }
            latestBackgroundSnapshot = ChatBackgroundSyncSnapshot(
                engine = nextEngine,
                running = response.running,
                busyKind = if (response.running) response.busyKind else null,
                busyReason = if (response.running) response.busyReason else null,
                busySince = if (response.running) response.busySince else null,
                backgroundTasks = resolvedBg,
                activeProgress = if (response.running) response.progress else null,
                queuedIds = if (response.running) response.queuedIds.toSet() else emptySet(),
                pendingInputs = pendingInputs?.inputs ?: prev?.pendingInputs,
                syncedAtMs = nowMs,
            )
        }
        val event = ChatBackgroundSyncEvent.AuthoritativeSync(
            response = response,
            pendingInputs = pendingInputs,
            syncedAtMs = nowMs,
        )
        _backgroundSyncEvents.tryEmit(event)
        return event
    }

    /**
     * Persists a message sent via Android's inline notification reply (`ChatReplyReceiver`)
     * into [LocalCache] and emits a live update so opening the app right after replying shows it.
     */
    fun recordInlineReplySent(response: ChatSendResponse) {
        val confirmed = buildList {
            add(response.userMessage)
            response.assistantMessage?.let { add(it) }
        }
        val synthetic = ChatMessagesResponse(
            messages = confirmed,
            engine = response.engine,
            running = response.running,
            busyKind = if (response.running) ChatBusyKinds.RUNNING else null,
            delta = true,
            afterFound = true,
        )
        applyAuthoritativeBackgroundSync(synthetic, pendingInputs = null)
    }

    fun loadCachedAgentSettings(): ChatAgentSettings? =
        localCache?.get<ChatAgentSettings>(AGENT_SETTINGS_CACHE_KEY)

    fun getAgentSettingsCacheTimestamp(): Long? =
        localCache?.getTimestamp(AGENT_SETTINGS_CACHE_KEY)

    fun saveCachedAgentSettings(settings: ChatAgentSettings) {
        localCache?.put(AGENT_SETTINGS_CACHE_KEY, settings)
    }

    suspend fun saveCachedAgentSettingsAsync(settings: ChatAgentSettings) {
        localCache?.putAsync(AGENT_SETTINGS_CACHE_KEY, settings)
    }

    fun loadLastSeenMessageId(): String? =
        localCache?.getString(lastSeenMsgIdCacheKey)?.takeIf { it.isNotBlank() }

    fun saveLastSeenMessageId(messageId: String) {
        val clean = messageId.trim()
        if (clean.isNotEmpty()) {
            localCache?.putString(lastSeenMsgIdCacheKey, clean)
        }
    }

    suspend fun saveLastSeenMessageIdAsync(messageId: String) {
        val clean = messageId.trim()
        if (clean.isNotEmpty()) {
            localCache?.putStringAsync(lastSeenMsgIdCacheKey, clean)
        }
    }

    fun loadCachedAgentUsage(): AgentUsageResponse? =
        localCache?.get<AgentUsageResponse>(UsageSummary.CACHE_AGENT_USAGE)

    fun getAgentUsageCacheTimestamp(): Long? =
        localCache?.getTimestamp(UsageSummary.CACHE_AGENT_USAGE)

    suspend fun saveCachedAgentUsageAsync(usage: AgentUsageResponse) {
        localCache?.putAsync(UsageSummary.CACHE_AGENT_USAGE, usage)
    }

    // ---------------------------------------------------------------- HTTP helpers

    private suspend fun executeRequest(
        method: String,
        path: String,
        jsonBody: String? = null,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        firstTailscaleTimeoutMs: Long? = null,
    ): String {
        val reqBody = when (method) {
            "POST", "PUT" -> (jsonBody ?: "{}").toRequestBody(jsonMediaType)
            else -> null
        }
        return when (val res = apiClient.executeRaw(
            method = method,
            pathOrUrl = path,
            requestBody = reqBody,
            timeoutMs = timeoutMs,
            firstTailscaleTimeoutMs = firstTailscaleTimeoutMs,
        )) {
            is ApiResult.Success -> res.data
            is ApiResult.Error -> {
                val serverMsg = runCatching {
                    val raw = res.rawBody
                    if (!raw.isNullOrBlank()) json.decodeFromString<ChatErrorPayload>(raw).error else null
                }.getOrNull()
                throw ChatApiException(
                    statusCode = res.statusCode,
                    message = serverMsg?.takeIf { it.isNotBlank() } ?: res.message,
                    rawBody = res.rawBody?.takeIf { it.isNotBlank() },
                )
            }
        }
    }

    // ---------------------------------------------------------------- Chat REST API

    suspend fun fetchMessages(
        before: String? = null,
        limit: Int = 50,
        includeId: String? = null,
        after: String? = null,
        compact: Boolean = false,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        firstTailscaleTimeoutMs: Long? = null,
    ): ChatMessagesResponse {
        val params = buildString {
            append("?limit=").append(limit)
            if (!before.isNullOrBlank()) {
                append("&before=").append(URLEncoder.encode(before, StandardCharsets.UTF_8.name()))
            }
            if (!after.isNullOrBlank()) {
                append("&after=").append(URLEncoder.encode(after, StandardCharsets.UTF_8.name()))
            }
            if (!includeId.isNullOrBlank()) {
                append("&include_id=").append(URLEncoder.encode(includeId, StandardCharsets.UTF_8.name()))
            }
            if (compact) {
                append("&compact=1")
            }
        }
        val text = executeRequest(
            method = "GET",
            path = "/pc/api/chat/messages$params",
            timeoutMs = timeoutMs,
            firstTailscaleTimeoutMs = firstTailscaleTimeoutMs,
        )
        val response = json.decodeFromString<ChatMessagesResponse>(text)
        if (response.deletedIds.isNotEmpty() || response.deletedAttachmentIds.isNotEmpty()) {
            withContext(Dispatchers.IO) { applyDeletions(response.deletedIds, response.deletedAttachmentIds) }
        }
        return response
    }

    suspend fun searchMessages(query: String, limit: Int = 100): ChatSearchResponse {
        val clean = query.trim()
        if (clean.isEmpty()) return ChatSearchResponse(query = "")
        val encoded = URLEncoder.encode(clean, StandardCharsets.UTF_8.name())
        val text = executeRequest("GET", "/pc/api/chat/search?q=$encoded&limit=$limit")
        return json.decodeFromString(text)
    }

    suspend fun sendMessage(
        text: String,
        clientId: String,
        attachments: List<ChatAttachment> = emptyList(),
        jobAttachments: List<ChatJobAttachment> = emptyList(),
        replyToId: String? = null,
        mode: String? = null,
    ): ChatSendResponse {
        val req = ChatSendRequest(
            text = text,
            clientId = clientId,
            attachments = attachments.takeIf { it.isNotEmpty() },
            jobAttachments = jobAttachments.takeIf { it.isNotEmpty() },
            replyToId = replyToId?.takeIf { it.isNotBlank() },
            mode = mode?.takeIf { it.isNotBlank() },
        )
        val raw = executeRequest("POST", "/pc/api/chat/send", json.encodeToString(req))
        return json.decodeFromString(raw)
    }

    suspend fun steerMessage(messageId: String): ChatSteerResponse {
        val req = ChatSteerRequest(messageId = messageId)
        val raw = executeRequest("POST", "/pc/api/chat/steer", json.encodeToString(req))
        return json.decodeFromString(raw)
    }

    suspend fun deleteMessage(messageId: String) {
        val encoded = URLEncoder.encode(messageId, StandardCharsets.UTF_8.name())
        val raw = executeRequest("DELETE", "/pc/api/chat/messages/$encoded")
        recordDeletion(messageId, raw)
    }

    /** Set one emoji on or off. Visual only: the server never starts an agent turn for it. */
    suspend fun setReaction(messageId: String, emoji: String, active: Boolean): ChatReactionResponse {
        val encoded = URLEncoder.encode(messageId, StandardCharsets.UTF_8.name())
        val body = json.encodeToString(ChatReactionRequest(emoji = emoji, active = active))
        val raw = executeRequest("POST", "/pc/api/chat/messages/$encoded/reaction", body)
        return json.decodeFromString(raw)
    }

    suspend fun deleteQueuedMessage(messageId: String, keepAttachments: Boolean = false): ChatDeleteResponse {
        val req = ChatDeleteQueuedRequest(id = messageId, keepAttachments = keepAttachments)
        val raw = executeRequest("POST", "/pc/api/chat/queued/delete", json.encodeToString(req))
        return recordDeletion(messageId, raw)
    }

    private suspend fun recordDeletion(messageId: String, raw: String): ChatDeleteResponse {
        val result = json.decodeFromString<ChatDeleteResponse>(raw)
        if (!result.deleted || result.id != messageId) throw IOException("Message was not deleted")
        withContext(Dispatchers.IO) { applyDeletions(setOf(messageId), result.deletedAttachmentIds) }
        return result
    }

    fun parseSteerErrorBody(rawBody: String?): ChatSteerErrorBody? {
        if (rawBody.isNullOrBlank()) return null
        return runCatching { json.decodeFromString<ChatSteerErrorBody>(rawBody) }.getOrNull()
    }

    suspend fun startNewChat(): ChatNewResponse {
        val raw = executeRequest("POST", "/pc/api/chat/new", "{}")
        return json.decodeFromString(raw)
    }

    /**
     * Attempts to interrupt an active generation if the server exposes `/pc/api/chat/stop`.
     * Returns true if interrupted, false if the server does not support stop (HTTP 404).
     */
    suspend fun interruptActiveTurn(): Boolean {
        return try {
            executeRequest("POST", "/pc/api/chat/stop", "{}", timeoutMs = 8_000L)
            true
        } catch (e: ChatApiException) {
            if (e.statusCode == 404) false else throw e
        }
    }

    suspend fun uploadAttachment(file: PickedLocalFile): ChatAttachment {
        if (file.bytes.size > MAX_ATTACHMENT_BYTES) {
            throw ChatApiException(413, "Attachment exceeds 15 MB limit")
        }
        val mime = file.mimeType.takeIf { it.isNotBlank() && !it.equals("application/json", ignoreCase = true) }
            ?: "application/octet-stream"
        val mediaType = mime.toMediaTypeOrNull() ?: "application/octet-stream".toMediaType()
        val encodedName = URLEncoder.encode(file.name, StandardCharsets.UTF_8.name()).replace("+", "%20")
        val binaryRes = apiClient.executeRaw(
            method = "POST",
            pathOrUrl = "/pc/api/chat/upload",
            requestBody = file.bytes.toRequestBody(mediaType),
            headers = mapOf(
                "X-Filename" to encodedName,
                "X-Mime-Type" to file.mimeType.ifBlank { "application/octet-stream" },
            ),
            timeoutMs = UPLOAD_TIMEOUT_MS,
        )
        when (binaryRes) {
            is ApiResult.Success -> return json.decodeFromString(binaryRes.data)
            is ApiResult.Error -> {
                // Backward compatibility: if server expects legacy JSON base64 upload (HTTP 400), fall back cleanly.
                if (binaryRes.statusCode != 400) {
                    val serverMsg = runCatching {
                        val raw = binaryRes.rawBody
                        if (!raw.isNullOrBlank()) json.decodeFromString<ChatErrorPayload>(raw).error else null
                    }.getOrNull()
                    throw ChatApiException(
                        statusCode = binaryRes.statusCode,
                        message = serverMsg?.takeIf { it.isNotBlank() } ?: binaryRes.message,
                        rawBody = binaryRes.rawBody?.takeIf { it.isNotBlank() },
                    )
                }
            }
        }
        val base64 = withContext(Dispatchers.Default) {
            Base64.encodeToString(file.bytes, Base64.NO_WRAP)
        }
        val req = ChatUploadRequest(
            name = file.name,
            mimeType = file.mimeType,
            dataBase64 = base64,
        )
        val raw = executeRequest(
            method = "POST",
            path = "/pc/api/chat/upload",
            jsonBody = json.encodeToString(req),
            timeoutMs = UPLOAD_TIMEOUT_MS,
        )
        return json.decodeFromString(raw)
    }

    /** Best-effort lightweight pre-warm (wakes radio/HTTP2 and primes pc-api T3 keep-alive; zero LLM tokens). */
    suspend fun prewarmChat() {
        runCatching {
            apiClient.executeRaw(
                method = "POST",
                pathOrUrl = "/pc/api/chat/prewarm",
                requestBody = "{}".toRequestBody(jsonMediaType),
                timeoutMs = PREWARM_TIMEOUT_MS,
            )
        }
    }

    // ---------------------------------------------------------------- Agent settings & switching

    suspend fun getAgentSettings(): ChatAgentSettings {
        val raw = executeRequest("GET", "/pc/api/chat/agent")
        val parsed = json.decodeFromString<ChatAgentSettings>(raw)
        saveCachedAgentSettingsAsync(parsed)
        return parsed
    }

    suspend fun updateAgentSettings(patch: ChatAgentSettingsPatch): ChatAgentSettings {
        val raw = executeRequest("POST", "/pc/api/chat/agent", json.encodeToString(patch))
        val parsed = json.decodeFromString<ChatAgentSettings>(raw)
        saveCachedAgentSettingsAsync(parsed)
        return parsed
    }

    suspend fun switchAgent(engine: String): ChatAgentState {
        val raw = executeRequest(
            method = "POST",
            path = "/pc/api/chat/agent/switch",
            jsonBody = json.encodeToString(ChatAgentSwitchRequest(engine = engine)),
            timeoutMs = 20_000L,
        )
        return json.decodeFromString(raw)
    }

    // ---------------------------------------------------------------- OG Link Previews

    fun getCachedLinkPreview(url: String): Pair<Boolean, LinkPreview?> {
        val key = url.trim()
        if (key.isEmpty()) return true to null
        val now = System.currentTimeMillis()
        synchronized(previewLock) {
            val entry = previewCache[key] ?: return false to null
            if (now >= entry.expiresAtMs) {
                previewCache.remove(key)
                return false to null
            }
            return true to entry.preview
        }
    }

    suspend fun fetchLinkPreview(url: String): LinkPreview? {
        val key = url.trim()
        if (key.isEmpty()) return null
        val (hit, cached) = getCachedLinkPreview(key)
        if (hit) return cached

        if (previewInFlight.putIfAbsent(key, true) != null) {
            // Another request for this exact URL is already in flight.
            return null
        }
        return try {
            val encoded = URLEncoder.encode(key, StandardCharsets.UTF_8.name())
            val raw = executeRequest(
                method = "GET",
                path = "/pc/api/chat/link-preview?url=$encoded",
                timeoutMs = LINK_PREVIEW_TIMEOUT_MS,
            )
            val parsed = json.decodeFromString<LinkPreviewResponse>(raw).preview
            val ttl = if (parsed != null) LINK_PREVIEW_HIT_TTL_MS else LINK_PREVIEW_MISS_TTL_MS
            synchronized(previewLock) {
                previewCache[key] = CachedPreview(parsed, System.currentTimeMillis() + ttl)
            }
            parsed
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            previewInFlight.remove(key)
        }
    }

    // ---------------------------------------------------------------- Live T3 Thread Status & Peek

    fun getCachedT3ThreadPeek(threadId: String): Pair<Boolean, T3ThreadPeekResponse?> {
        val key = threadId.trim()
        if (key.isEmpty()) return true to null
        val now = System.currentTimeMillis()
        synchronized(peekLock) {
            val entry = peekCache[key] ?: return false to null
            if (now >= entry.expiresAtMs) {
                peekCache.remove(key)
                return false to null
            }
            return true to entry.peek
        }
    }

    suspend fun fetchT3ThreadPeek(
        threadId: String,
        forceRefresh: Boolean = false,
    ): T3ThreadPeekResponse? {
        val key = threadId.trim()
        if (key.isEmpty()) return null
        if (!forceRefresh) {
            val (hit, cached) = getCachedT3ThreadPeek(key)
            if (hit) return cached
        }
        if (!forceRefresh && peekInFlight.putIfAbsent(key, true) != null) {
            return null
        }
        return try {
            val encoded = URLEncoder.encode(key, StandardCharsets.UTF_8.name())
            val raw = executeRequest(
                method = "GET",
                path = "/pc/api/chat/t3-thread?threadId=$encoded",
                timeoutMs = T3_PEEK_TIMEOUT_MS,
            )
            val parsed = json.decodeFromString<T3ThreadPeekResponse>(raw)
            val ttl = if (parsed.status == "working") T3_PEEK_WORKING_TTL_MS else T3_PEEK_SETTLED_TTL_MS
            synchronized(peekLock) {
                peekCache[key] = CachedThreadPeek(parsed, System.currentTimeMillis() + ttl)
            }
            parsed
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            if (!forceRefresh) {
                peekInFlight.remove(key)
            }
        }
    }

    // ---------------------------------------------------------------- Wave 2: Pending requests, T3 queue, usage & image download

    fun lastSeenRecentTs(): Double = localCache?.get<Double>(seenRecentKey) ?: 0.0

    fun saveSeenRecent(ts: Double) {
        localCache?.put(seenRecentKey, ts)
    }

    suspend fun fetchBackgroundThreads(): ChatSseEvent.Threads =
        json.decodeFromString(executeRequest("GET", "/pc/api/chat/threads?force=1"))

    suspend fun stopBackgroundThread(threadId: String) {
        executeRequest("POST", "/pc/api/chat/threads/stop", json.encodeToString(mapOf("thread_id" to threadId)))
    }

    suspend fun unwatchBackgroundThread(threadId: String) {
        executeRequest("POST", "/pc/api/chat/threads/unwatch", json.encodeToString(mapOf("thread_id" to threadId)))
    }

    suspend fun clearRecentThreads(): ChatSseEvent.Threads =
        json.decodeFromString(executeRequest("POST", "/pc/api/chat/threads/clear-recent"))

    /** Native T3 question + secret cards for the active thread and its background agents. */
    suspend fun fetchPendingInputs(
        timeoutMs: Long = 10_000L,
        firstTailscaleTimeoutMs: Long? = null,
    ): PendingInputsSnapshot {
        val raw = executeRequest(
            method = "GET",
            path = "/pc/api/chat/pending-input",
            timeoutMs = timeoutMs,
            firstTailscaleTimeoutMs = firstTailscaleTimeoutMs,
        )
        val parsed = json.decodeFromString<PendingInputsResponse>(raw)
        val cleanBg = parsed.backgroundTasks.filter { it.title.isNotBlank() || !it.threadId.isNullOrBlank() }
        saveCachedPendingInputs(parsed.pendingInputs, cleanBg)
        return PendingInputsSnapshot(
            inputs = PendingInputParser.parseAll(parsed.pendingInputs),
            backgroundTasks = cleanBg,
        )
    }

    /**
     * POST `/pc/api/chat/pending-input/answer`. For secrets the body is the only place the
     * values exist; it is never logged or kept, and the response never echoes them.
     */
    suspend fun answerPendingInput(body: JsonObject): List<PendingUserRequest> {
        val raw = executeRequest(
            method = "POST",
            path = "/pc/api/chat/pending-input/answer",
            jsonBody = body.toString(),
            timeoutMs = 20_000L,
        )
        val parsed = json.decodeFromString<PendingInputsResponse>(raw)
        val remaining = PendingInputParser.parseAll(parsed.pendingInputs)
        val cleanBg = parsed.backgroundTasks.filter { it.title.isNotBlank() || !it.threadId.isNullOrBlank() }
        saveCachedPendingInputs(parsed.pendingInputs, cleanBg)
        latestBackgroundSnapshot = latestBackgroundSnapshot?.copy(
            pendingInputs = remaining,
            syncedAtMs = clockMs(),
        )
        return remaining
    }

    suspend fun fetchQueue(): List<QueuedRunItem> {
        val raw = executeRequest("GET", "/pc/api/chat/queue", timeoutMs = 10_000L)
        val parsed = json.decodeFromString<ChatQueueResponse>(raw)
        return parsed.items.mapNotNull { QueuedRunParser.parse(it) }
    }

    suspend fun performQueueAction(
        action: String,
        queuedRunId: String,
        text: String? = null,
        targetRunId: String? = null,
    ): ChatQueueActionResponse {
        val body = ChatQueueActionRequest(
            action = action,
            queuedRunId = queuedRunId,
            text = text?.takeIf { it.isNotBlank() },
            targetRunId = targetRunId?.takeIf { it.isNotBlank() },
        )
        val raw = executeRequest(
            method = "POST",
            path = "/pc/api/chat/queue/action",
            jsonBody = json.encodeToString(body),
            timeoutMs = 15_000L,
        )
        return json.decodeFromString(raw)
    }

    suspend fun fetchAgentUsage(force: Boolean = false): AgentUsageResponse {
        val path = if (force) "/pc/api/agent/usage?refresh=1" else "/pc/api/agent/usage"
        val raw = executeRequest("GET", path, timeoutMs = 15_000L)
        val parsed = json.decodeFromString<AgentUsageResponse>(raw)
        saveCachedAgentUsageAsync(parsed)
        return parsed
    }

    suspend fun downloadAttachmentBytes(source: ChatAttachmentSource): ByteArray = withContext(Dispatchers.IO) {
        val reqBuilder = Request.Builder()
            .url(source.uri)
            .header("User-Agent", PcApiClient.USER_AGENT)
        for ((k, v) in source.headers) {
            reqBuilder.header(k, v)
        }
        val client = baseHttpClient.newBuilder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .build()
        client.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("Failed to load image (HTTP ${resp.code})")
            }
            val bytes = resp.body?.bytes() ?: throw IOException("Empty image body")
            if (bytes.isEmpty()) throw IOException("Empty image body")
            bytes
        }
    }

    /**
     * Streams an attachment to [dest] using the authenticated client with chunked progress updates
     * and automatic Tailscale -> Cloudflare failover. Writes to a `.part` sibling first and renames
     * on success so a cancelled or failed fetch never leaves a truncated file.
     */
    suspend fun downloadAttachmentToFile(
        pathOrUrl: String,
        dest: java.io.File,
        expectedBytes: Long = 0L,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ) {
        val primary = resolveAttachmentSource(pathOrUrl)
        try {
            downloadAttachmentToFile(primary, dest, expectedBytes, onProgress)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            val fallback = resolveCloudflareAttachmentSource(pathOrUrl)
            if (fallback != null && fallback.uri != primary.uri) {
                reportTailscaleStreamingFailure()
                downloadAttachmentToFile(fallback, dest, expectedBytes, onProgress)
            } else {
                throw e
            }
        }
    }

    /**
     * Streams an attachment from [source] to [dest] in 64 KB chunks without using OkHttp's HTTP
     * disk cache and without an overall call timeout.
     */
    suspend fun downloadAttachmentToFile(
        source: ChatAttachmentSource,
        dest: java.io.File,
        expectedBytes: Long = 0L,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): Unit = withContext(Dispatchers.IO) {
        val reqBuilder = Request.Builder()
            .url(source.uri)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .header("User-Agent", PcApiClient.USER_AGENT)
        for ((k, v) in source.headers) {
            reqBuilder.header(k, v)
        }
        val client = baseHttpClient.newBuilder()
            .cache(null)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
        dest.parentFile?.mkdirs()
        val tmp = java.io.File(dest.parentFile, dest.name + ".part")
        try {
            client.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("Download failed (HTTP ${resp.code})")
                }
                val body = resp.body ?: throw IOException("Empty file body")
                val contentLen = body.contentLength()
                val totalBytes = if (contentLen > 0L) contentLen else expectedBytes.coerceAtLeast(0L)
                var downloaded = 0L
                var lastEmitMs = 0L
                onProgress(0L, totalBytes)
                body.byteStream().use { input ->
                    tmp.outputStream().buffered(64 * 1024).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            if (n == 0) continue
                            out.write(buf, 0, n)
                            downloaded += n
                            val now = System.currentTimeMillis()
                            if (now - lastEmitMs >= DOWNLOAD_PROGRESS_EMIT_MS) {
                                lastEmitMs = now
                                val effectiveTotal = if (totalBytes > 0L) maxOf(totalBytes, downloaded) else 0L
                                onProgress(downloaded, effectiveTotal)
                            }
                        }
                        out.flush()
                    }
                }
                val finalTotal = if (totalBytes > 0L) maxOf(totalBytes, downloaded) else downloaded
                onProgress(downloaded, finalTotal)
            }
            if (tmp.length() <= 0L) throw IOException("Empty file body")
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) throw IOException("Could not store file")
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    // ---------------------------------------------------------------- Live SSE Stream

    /**
     * Opens a resilient Server-Sent Events stream to `/pc/api/chat/events` with automatic
     * reconnect backoff (1.5s -> 15s), immediate reconnect on Cloudflare/Tailscale transport
     * switches, and a watchdog read timeout (65s).
     */
    fun observeChatEvents(): Flow<ChatEventStreamItem> = channelFlow {
        val activeCallRef = AtomicReference<Call?>(null)
        val activeTransportRef = AtomicReference<ApiTransport?>(null)
        val transportSwitched = AtomicBoolean(false)
        val lastEventIdRef = AtomicReference<String?>(null)
        val serverIdRef = AtomicReference<String?>(null)

        val transportWatcher = launch(Dispatchers.IO) {
            apiClient.activeTransport.drop(1).collect { newTransport ->
                val opened = activeTransportRef.get()
                if (opened != null && newTransport != opened) {
                    transportSwitched.set(true)
                    activeCallRef.get()?.cancel()
                }
            }
        }

        try {
            var retryDelayMs = SSE_INITIAL_RETRY_MS
            while (currentCoroutineContext().isActive) {
                transportSwitched.set(false)
                val target = apiClient.resolveApiTarget()
                activeTransportRef.set(target.transport)
                val reqBuilder = Request.Builder()
                    .url("${target.baseUrl}/pc/api/chat/events")
                    .header("Accept", "text/event-stream")
                    .header("Cache-Control", "no-cache")
                    .header("User-Agent", PcApiClient.USER_AGENT)
                lastEventIdRef.get()?.takeIf { it.isNotBlank() }?.let { lastId ->
                    reqBuilder.header("Last-Event-ID", lastId)
                    serverIdRef.get()?.takeIf { it.isNotBlank() }?.let { sid ->
                        reqBuilder.header("X-Chat-Server-ID", sid)
                    }
                }
                for ((k, v) in target.headers) {
                    reqBuilder.header(k, v)
                }

                val sseClient = baseHttpClient.newBuilder()
                    .connectTimeout(
                        if (target.transport == ApiTransport.TAILSCALE) 2_500L else 12_000L,
                        TimeUnit.MILLISECONDS,
                    )
                    .readTimeout(SSE_READ_WATCHDOG_SEC, TimeUnit.SECONDS)
                    .writeTimeout(15, TimeUnit.SECONDS)
                    .callTimeout(0, TimeUnit.MILLISECONDS)
                    .build()

                val call = sseClient.newCall(reqBuilder.build())
                activeCallRef.set(call)
                var connectedEmitted = false
                var sawHttpResponse = false
                try {
                    call.execute().use { resp ->
                        sawHttpResponse = true
                        if (!resp.isSuccessful) {
                            throw IOException("SSE HTTP ${resp.code}")
                        }
                        val source = resp.body?.source() ?: throw IOException("Empty SSE body")
                        val buf = StringBuilder()

                        while (currentCoroutineContext().isActive && !source.exhausted()) {
                            val line = source.readUtf8Line() ?: break
                            buf.append(line).append('\n')
                            if (line.isEmpty()) {
                                val parsed = ChatLogic.parseChatSseBlocks(buf.toString(), json)
                                buf.clear()
                                buf.append(parsed.rest)
                                parsed.lastEventId?.let { lastEventIdRef.set(it) }
                                for (ev in parsed.events) {
                                    if (ev is ChatSseEvent.Snapshot) {
                                        applyDeletions(ev.deletedIds, ev.deletedAttachmentIds)
                                        if (ev.lastEventId != null) {
                                            lastEventIdRef.set(ev.lastEventId.toString())
                                        }
                                        ev.serverId?.takeIf { it.isNotBlank() }?.let { serverIdRef.set(it) }
                                    }
                                    retryDelayMs = SSE_INITIAL_RETRY_MS
                                    if (!connectedEmitted) {
                                        connectedEmitted = true
                                        send(ChatEventStreamItem.ConnectionChanged(true))
                                    }
                                    if (ev is ChatSseEvent.MessageDeleted) {
                                        applyDeletions(setOf(ev.id), ev.deletedAttachmentIds)
                                    }
                                    send(ChatEventStreamItem.Event(ev))
                                }
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    call.cancel()
                    throw e
                } catch (_: Exception) {
                    // If Tailscale failed at transport level (before HTTP response), flip immediately to Cloudflare.
                    if (!sawHttpResponse &&
                        !transportSwitched.get() &&
                        target.transport == ApiTransport.TAILSCALE
                    ) {
                        apiClient.reportTailscaleFailure()
                        if (apiClient.activeTransport.value == ApiTransport.CLOUDFLARE) {
                            transportSwitched.set(true)
                        }
                    }
                } finally {
                    activeCallRef.compareAndSet(call, null)
                    if (connectedEmitted) {
                        send(ChatEventStreamItem.ConnectionChanged(false))
                    }
                }

                if (!currentCoroutineContext().isActive) break
                if (transportSwitched.getAndSet(false)) {
                    retryDelayMs = SSE_INITIAL_RETRY_MS
                    continue
                }
                delay(retryDelayMs)
                retryDelayMs = min(retryDelayMs * 2L, SSE_MAX_RETRY_MS)
            }
        } finally {
            transportWatcher.cancel()
            activeCallRef.getAndSet(null)?.cancel()
        }
    }.flowOn(Dispatchers.IO)

    companion object {
        private val UPLOAD_ID = Regex("[0-9a-f]{16}")
        private const val CHAT_STATE_CACHE_KEY = "chat:state"
        private const val PENDING_INPUTS_CACHE_KEY = "chat:pending_inputs"
        private const val AGENT_SETTINGS_CACHE_KEY = "agent:settings"
        private const val LAST_SEEN_MSG_ID_CACHE_KEY = "chat:last_seen_msg_id"
        private const val MAX_CACHED_MESSAGES = 80
        private const val DEFAULT_TIMEOUT_MS = 15_000L
        private const val PUSH_PREFETCH_TIMEOUT_MS = 4_500L
        private const val PUSH_PREFETCH_TAILSCALE_TIMEOUT_MS = 1_500L
        private const val BACKGROUND_SNAPSHOT_MAX_AGE_MS = 5L * 60L * 1000L
        private const val PENDING_INPUTS_CACHE_MAX_AGE_MS = 3L * 60L * 1000L
        private const val PREWARM_TIMEOUT_MS = 3_000L
        private const val UPLOAD_TIMEOUT_MS = 60_000L
        private const val LINK_PREVIEW_TIMEOUT_MS = 8_000L
        private const val LINK_PREVIEW_MAX_ENTRIES = 128
        private const val LINK_PREVIEW_HIT_TTL_MS = 6L * 60L * 60L * 1000L
        private const val LINK_PREVIEW_MISS_TTL_MS = 10L * 60L * 1000L
        private const val T3_PEEK_TIMEOUT_MS = 8_000L
        private const val T3_PEEK_MAX_ENTRIES = 48
        private const val T3_PEEK_WORKING_TTL_MS = 12_000L
        private const val T3_PEEK_SETTLED_TTL_MS = 60_000L
        private const val SSE_INITIAL_RETRY_MS = 1_000L
        private const val SSE_MAX_RETRY_MS = 15_000L
        private const val SSE_READ_WATCHDOG_SEC = 35L
        private const val DOWNLOAD_PROGRESS_EMIT_MS = 100L
    }
}
