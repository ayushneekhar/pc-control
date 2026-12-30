package com.neekhar.pccontrol.feature.chat

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.neekhar.pccontrol.core.network.PcApiClient
import com.neekhar.pccontrol.core.storage.AppPrefs
import com.neekhar.pccontrol.core.storage.LocalCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
class ChatPushHydrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakePreferencesDataStore(
        initial: Preferences = emptyPreferences(),
    ) : DataStore<Preferences> {
        private val state = MutableStateFlow(initial)
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val updated = transform(state.value)
            state.value = updated
            return updated
        }
    }

    private fun jsonResponse(chain: Interceptor.Chain, body: String, code: Int = 200): Response =
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // ---------------------------------------------------------------- Payload parsing & seeding

    @Test
    fun payloadParser_extractsMessageSeedAndRespectsSpecialCases() {
        val normal = ChatPushPayload.fromFcmData(
            mapOf(
                "id" to "push-1",
                "title" to "Claude",
                "body" to "Short preview",
                "chat_event" to "message",
                "chat_msg_id" to "m-42",
                "chat_role" to "assistant",
                "chat_engine" to "claude",
                "chat_status" to "done",
                "chat_created_at" to "1700000123.5",
                "chat_reply_to" to "u-41",
                "chat_running" to "0",
                "chat_text" to "## Full markdown\n\nAll good!",
            ),
        )
        val seed = normal.toSeedMessage(fallbackCreatedAtSec = 999.0)
        assertNotNull(seed)
        assertEquals("m-42", seed!!.id)
        assertEquals(ChatRoles.ASSISTANT, seed.role)
        assertEquals(ChatEngines.CLAUDE, seed.engine)
        assertEquals(ChatStatuses.DONE, seed.status)
        assertEquals("## Full markdown\n\nAll good!", seed.text)
        assertEquals(1700000123.5, seed.createdAt, 0.0001)
        assertEquals("u-41", seed.replyToLegacyId())
        assertTrue(seed.pushSeeded)
        assertFalse(seed.optimistic)
        assertEquals(false, normal.running)

        // Error reply
        val errPayload = ChatPushPayload.fromFcmData(
            mapOf(
                "id" to "push-err",
                "title" to "Claude · Error",
                "body" to "Timeout",
                "chat_event" to "message",
                "chat_msg_id" to "m-err",
                "chat_status" to "error",
                "chat_error" to "Upstream 504",
                "chat_running" to "0",
            ),
        )
        val errSeed = errPayload.toSeedMessage(fallbackCreatedAtSec = 200.0)
        assertNotNull(errSeed)
        assertEquals(ChatStatuses.ERROR, errSeed!!.status)
        assertEquals("Upstream 504", errSeed.error)

        // Attachment-only reply (empty chat_text + chat_has_attachments=1) must skip seeding a blank bubble
        val attOnly = ChatPushPayload.fromFcmData(
            mapOf(
                "id" to "push-att",
                "title" to "Claude",
                "body" to "Sent an image",
                "chat_event" to "message",
                "chat_msg_id" to "m-att",
                "chat_has_attachments" to "1",
                "chat_text" to "",
            ),
        )
        assertNull(attOnly.toSeedMessage(fallbackCreatedAtSec = 300.0))

        // Pending input push must NOT seed a chat message bubble
        val pendingInput = ChatPushPayload.fromFcmData(
            mapOf(
                "id" to "push-q",
                "title" to "Agent asked a question",
                "body" to "Deploy now?",
                "chat_event" to "pending_input",
                "chat_pending_kind" to "question",
                "chat_request_id" to "req-1",
                "chat_thread_id" to "thr-1",
            ),
        )
        assertTrue(pendingInput.isPendingInput)
        assertNull(pendingInput.toSeedMessage(fallbackCreatedAtSec = 400.0))

        // Legacy server payload without chat_msg_id must NOT invent a synthetic ID
        val legacy = ChatPushPayload.fromFcmData(
            mapOf(
                "id" to "push-legacy",
                "title" to "Claude",
                "body" to "Legacy preview only",
            ),
        )
        assertNull(legacy.toSeedMessage(fallbackCreatedAtSec = 500.0))

        // OTA trigger push is ignored
        val ota = ChatPushPayload.fromFcmData(
            mapOf(
                "id" to "ota-trigger-123",
                "title" to "OTA",
                "body" to "Updating",
                "chat_msg_id" to "m-ota",
                "chat_text" to "ignore me",
            ),
        )
        assertTrue(ota.isOtaTrigger)
        assertNull(ota.toSeedMessage(fallbackCreatedAtSec = 600.0))
    }

    @Test
    fun upsertPushSeed_neverDowngradesAuthoritativeMessageAndCursorSkipsSeed() {
        val u1 = ChatMessage(id = "u-1", role = ChatRoles.USER, text = "hi", createdAt = 10.0)
        val a1Authoritative = ChatMessage(
            id = "a-1",
            role = ChatRoles.ASSISTANT,
            text = "Full authoritative response with attachment",
            createdAt = 11.0,
            attachments = listOf(ChatAttachment(id = "att-1", name = "chart.png", kind = "image", url = "/pc/api/chat/file/att-1")),
            pushSeeded = false,
        )
        val a1TruncatedSeed = ChatMessage(
            id = "a-1",
            role = ChatRoles.ASSISTANT,
            text = "Truncated...",
            createdAt = 11.0,
            pushSeeded = true,
        )

        // Must NOT overwrite authoritative message with a late push seed
        val preserved = ChatLogic.upsertPushSeedMessage(listOf(u1, a1Authoritative), a1TruncatedSeed)
        assertEquals(2, preserved.size)
        assertEquals("Full authoritative response with attachment", preserved[1].text)
        assertFalse(preserved[1].pushSeeded)
        assertEquals(1, preserved[1].attachments?.size)

        // Adding a genuinely new push seed a-2
        val a2Seed = ChatMessage(
            id = "a-2",
            role = ChatRoles.ASSISTANT,
            text = "Seeded preview",
            createdAt = 12.0,
            pushSeeded = true,
        )
        val withSeed = ChatLogic.upsertPushSeedMessage(preserved, a2Seed)
        assertEquals(listOf("u-1", "a-1", "a-2"), withSeed.map { it.id })
        assertTrue(withSeed.last().pushSeeded)

        // Delta cursor MUST skip pushSeeded a-2 and pick authoritative a-1
        assertEquals("a-1", ChatLogic.latestAuthoritativeMessageId(withSeed))

        // Authoritative delta reconciles a-2 in-place with zero duplicates
        val a2Full = a2Seed.copy(
            text = "Seeded preview + full markdown tail",
            pushSeeded = false,
        )
        val reconciled = ChatLogic.mergeDeltaMessages(withSeed, listOf(a2Full))
        assertEquals(listOf("u-1", "a-1", "a-2"), reconciled.map { it.id })
        assertEquals("Seeded preview + full markdown tail", reconciled.last().text)
        assertFalse(reconciled.last().pushSeeded)
        assertEquals("a-2", ChatLogic.latestAuthoritativeMessageId(reconciled))
    }

    @Test
    fun reducerOnPushSeed_clearsStaleBusyStateWhenFinishedAndKeepsRunningOnMidTurn() {
        val streaming = ChatMessage(
            id = "a-stream",
            role = ChatRoles.ASSISTANT,
            text = "Partial...",
            createdAt = 20.0,
            status = ChatStatuses.STREAMING,
        )
        val busyState = ChatUiState(
            messages = listOf(
                ChatMessage(id = "u-1", role = ChatRoles.USER, text = "go", createdAt = 19.0),
                streaming,
            ),
            running = true,
            busyKind = ChatBusyKinds.RUNNING,
            busyReason = "Working",
            busySince = 19.0,
            activeProgress = ChatProgress(engine = ChatEngines.CLAUDE, started = 19.0),
            loadingInitial = false,
        )

        // Mid-turn push keeps running=true
        val midSeed = ChatMessage(
            id = "a-mid",
            role = ChatRoles.ASSISTANT,
            text = "Step 1 done",
            createdAt = 21.0,
            pushSeeded = true,
        )
        val afterMid = ChatReducer.onPushSeed(busyState, midSeed, running = true)
        assertTrue(afterMid.running)
        assertEquals(ChatBusyKinds.RUNNING, afterMid.busyKind)
        assertTrue(afterMid.messages.any { it.id == "a-mid" && it.pushSeeded })

        // Final reply push with running=false clears busy state and strips stale streaming placeholder
        val finalSeed = ChatMessage(
            id = "a-final",
            role = ChatRoles.ASSISTANT,
            text = "All finished!",
            createdAt = 22.0,
            pushSeeded = true,
        )
        val afterFinal = ChatReducer.onPushSeed(afterMid, finalSeed, running = false)
        assertFalse(afterFinal.running)
        assertNull(afterFinal.busyKind)
        assertNull(afterFinal.activeProgress)
        assertFalse(afterFinal.messages.any { it.isStreaming })
        assertEquals(listOf("u-1", "a-mid", "a-final"), afterFinal.messages.map { it.id })
    }

    // ---------------------------------------------------------------- End-to-end repository + ViewModel

    @Test
    fun deleteAndRemoteSyncPurgeCacheAndExclusiveFilesAcrossColdStart() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val root = tempFolder.newFolder("delete-cache")
            val history = root.resolve("history")
            val privateId = "0123456789abcdef"
            val sharedId = "fedcba9876543210"
            val privateFile = root.resolve(ChatFileFormat.cacheRelativePath(privateId, "private.txt"))
            val sharedFile = root.resolve(ChatFileFormat.cacheRelativePath(sharedId, "shared.txt"))
            for (file in listOf(privateFile, sharedFile)) {
                file.parentFile!!.mkdirs()
                file.writeText("contents")
            }
            val prefs = AppPrefs(
                dataStore = FakePreferencesDataStore(
                    initial = preferencesOf(stringPreferencesKey("server_url") to "https://host.ts.net"),
                ),
                scope = scope,
            )
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                when (request.method) {
                    "DELETE" -> {
                        assertEquals("/pc/api/chat/messages/u", request.url.encodedPath)
                        jsonResponse(chain, """{"id":"u","deleted":true,"deleted_attachment_ids":["$privateId"]}""")
                    }
                    else -> jsonResponse(chain, """{"delta":true,"after_found":true,"messages":[],
                        "deleted_ids":["u","a"],"deleted_attachment_ids":["$sharedId","../history"]}""")
                }
            }.build()
            val api = PcApiClient(prefs = prefs, okHttpClient = http, getRetryBackoffMs = 0L)
            fun repository() = ChatRepository(api, LocalCache(history, api.json), cacheDir = root)
            val repo = repository()
            val shared = ChatAttachment(sharedId, "shared.txt")
            val user = ChatMessage("u", ChatRoles.USER, attachments = listOf(shared, ChatAttachment(privateId, "private.txt")))
            val assistant = ChatMessage("a", ChatRoles.ASSISTANT, attachments = listOf(shared))
            val messages = listOf(user, assistant)
            repo.saveCachedChatState(messages, ChatEngines.CLAUDE, false)
            repo.deleteMessage("u")
            assertFalse(privateFile.parentFile!!.exists())
            assertTrue(sharedFile.exists())
            // A debounced save that started before the DELETE must not undo it.
            repo.saveCachedChatState(messages, ChatEngines.CLAUDE, false)
            assertEquals(listOf(assistant), repository().loadCachedChatState()!!.messages)
            val delta = repo.fetchMessages(after = "a")
            assertTrue(repo.loadCachedChatState()!!.messages.isEmpty())
            assertFalse(sharedFile.parentFile!!.exists())
            repo.applyAuthoritativeBackgroundSync(delta.copy(messages = messages))
            val cold = repository().loadCachedChatState()!!
            assertTrue(cold.messages.isEmpty())
            assertEquals(setOf("u", "a"), cold.deletedIds)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun fcmSeedAndBackgroundSync_updatesWarmViewModelAndPersistsForColdStart() = runBlocking {
        val prefsScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val cacheDir = tempFolder.newFolder("chat-push-cache")
        var nowMs = 1_700_000_000_000L
        val requestedAfter = AtomicReference<String?>(null)
        val failNetwork = AtomicReference(false)
        try {
            val prefs = AppPrefs(
                dataStore = FakePreferencesDataStore(
                    initial = preferencesOf(stringPreferencesKey("server_url") to "https://host.ts.net"),
                ),
                scope = prefsScope,
            )
            val okHttp = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    if (failNetwork.get()) throw IOException("offline")
                    val url = chain.request().url
                    when {
                        url.encodedPath == "/pc/api/chat/messages" -> {
                            requestedAfter.set(url.queryParameter("after"))
                            jsonResponse(
                                chain,
                                """
                                {
                                  "messages": [
                                    {
                                      "id": "a-2",
                                      "role": "assistant",
                                      "engine": "claude",
                                      "text": "Authoritative full reply with **markdown** and attachments",
                                      "created_at": 102.0,
                                      "status": "done",
                                      "reply_to": "u-2",
                                      "attachments": [
                                        {"id": "att-9", "name": "plot.png", "mime_type": "image/png", "size_bytes": 1024, "kind": "image", "url": "/pc/api/chat/file/att-9"}
                                      ]
                                    }
                                  ],
                                  "engine": "claude",
                                  "running": false,
                                  "has_more": false,
                                  "delta": true,
                                  "after_found": true,
                                  "ts": 1700000102
                                }
                                """.trimIndent(),
                            )
                        }
                        url.encodedPath == "/pc/api/chat/pending-input" -> {
                            jsonResponse(
                                chain,
                                """
                                {
                                  "ok": true,
                                  "threadId": "thr-1",
                                  "engine": "claude",
                                  "pendingInputs": [
                                    {
                                      "kind": "question",
                                      "requestId": "req-7",
                                      "threadId": "thr-1",
                                      "questions": [
                                        {
                                          "id": "q1",
                                          "question": "Merge to main?",
                                          "options": [{"label": "Yes", "value": "yes"}]
                                        }
                                      ]
                                    }
                                  ],
                                  "backgroundTasks": [],
                                  "ts": 1700000103
                                }
                                """.trimIndent(),
                            )
                        }
                        else -> jsonResponse(chain, "{}")
                    }
                }
                .build()

            val api = PcApiClient(prefs = prefs, okHttpClient = okHttp, getRetryBackoffMs = 0L)
            val cache = LocalCache(directory = cacheDir, json = api.json, clockMs = { nowMs })
            val repo = ChatRepository(apiClient = api, localCache = cache, clockMs = { nowMs })

            // Pre-existing chat history before backgrounding
            val u1 = ChatMessage(id = "u-1", role = ChatRoles.USER, text = "hello", createdAt = 100.0)
            val u2 = ChatMessage(id = "u-2", role = ChatRoles.USER, text = "run analysis", createdAt = 101.0)
            repo.saveCachedChatState(listOf(u1, u2), engine = ChatEngines.CLAUDE, hasMore = false)
            repo.saveLastSeenMessageId("u-2")

            // Warm ViewModel alive while app is in background (isForeground = false)
            val warmVm = ChatViewModel(repository = repo, appPrefs = prefs)
            assertEquals(listOf("u-1", "u-2"), warmVm.uiState.value.messages.map { it.id })
            assertFalse(warmVm.uiState.value.loadingInitial)

            // Collect UI events to verify auto-scroll on resume
            val emittedEvents = CopyOnWriteArrayList<ChatUiEvent>()
            val eventCollector = launch(Dispatchers.Unconfined) {
                warmVm.events.collect { emittedEvents.add(it) }
            }

            // Stage A: FCM arrives while app is backgrounded -> immediate push seed
            val pushPayload = ChatPushPayload.fromFcmData(
                mapOf(
                    "id" to "push-a2",
                    "title" to "Claude",
                    "body" to "Authoritative full reply...",
                    "chat_event" to "message",
                    "chat_msg_id" to "a-2",
                    "chat_role" to "assistant",
                    "chat_engine" to "claude",
                    "chat_status" to "done",
                    "chat_created_at" to "102.0",
                    "chat_reply_to" to "u-2",
                    "chat_running" to "0",
                    "chat_text" to "Authoritative full reply...",
                    "chat_text_truncated" to "1",
                ),
            )
            val seeded = repo.seedFromPush(pushPayload)
            assertNotNull(seeded)

            // Warm ViewModel ALREADY has the seeded reply in StateFlow before network sync even starts!
            val afterSeedState = withTimeout(2_000L) {
                warmVm.uiState.first { state -> state.messages.any { it.id == "a-2" } }
            }
            assertEquals(listOf("u-1", "u-2", "a-2"), afterSeedState.messages.map { it.id })
            assertTrue(afterSeedState.messages.last().pushSeeded)
            assertFalse(afterSeedState.running)
            assertEquals("u-2", afterSeedState.newDividerAfterMessageId)

            // Stage C: Background pre-sync fetches delta using ?after=u-2 (skipping pushSeeded a-2!)
            val syncEvent = repo.syncFromPush(pushPayload)
            assertNotNull(syncEvent)
            assertEquals("u-2", requestedAfter.get())

            // Warm ViewModel seamlessly reconciles a-2 in-place to full authoritative message with zero duplicates!
            val afterSyncState = withTimeout(2_000L) {
                warmVm.uiState.first { state ->
                    state.messages.lastOrNull()?.let { it.id == "a-2" && !it.pushSeeded } == true
                }
            }
            assertEquals(listOf("u-1", "u-2", "a-2"), afterSyncState.messages.map { it.id })
            assertEquals(
                "Authoritative full reply with **markdown** and attachments",
                afterSyncState.messages.last().text,
            )
            assertEquals(1, afterSyncState.messages.last().attachments?.size)

            // Also test pending-input push sync caches question card
            val pendingPush = ChatPushPayload.fromFcmData(
                mapOf(
                    "id" to "push-q1",
                    "title" to "Agent asked a question",
                    "body" to "Merge to main?",
                    "chat_event" to "pending_input",
                    "chat_pending_kind" to "question",
                    "chat_request_id" to "req-7",
                    "chat_thread_id" to "thr-1",
                ),
            )
            assertNull(repo.seedFromPush(pendingPush))
            assertNotNull(repo.syncFromPush(pendingPush))
            val withQuestion = withTimeout(2_000L) {
                warmVm.uiState.first { it.pendingRequests.any { req -> req.requestId == "req-7" } }
            }
            assertEquals(1, withQuestion.pendingRequests.size)
            assertEquals("Merge to main?", withQuestion.pendingRequests.first().questions.first().question)

            // Resuming warm ViewModel emits immediate non-animated ScrollToBottom
            warmVm.setForeground(true)
            assertTrue(emittedEvents.any { it is ChatUiEvent.ScrollToBottom && !it.animated })
            warmVm.setForeground(false)
            eventCollector.cancel()

            // ---- Simulate FULL COLD START (process killed, brand-new LocalCache + ChatRepository + ChatViewModel, network offline!) ----
            failNetwork.set(true)
            val coldCache = LocalCache(directory = cacheDir, json = api.json, clockMs = { nowMs + 5_000L })
            val coldRepo = ChatRepository(apiClient = api, localCache = coldCache, clockMs = { nowMs + 5_000L })
            // Re-seed lastSeenId to u-2 as if user hadn't opened Chat yet before process kill
            coldRepo.saveLastSeenMessageId("u-2")
            val coldVm = ChatViewModel(repository = coldRepo, appPrefs = prefs)

            // Frame 0 on cold start (ZERO network calls): full authoritative reply + pending question card already hydrated!
            val coldFrame0 = coldVm.uiState.value
            assertFalse(coldFrame0.loadingInitial)
            assertFalse(coldFrame0.running)
            assertEquals(listOf("u-1", "u-2", "a-2"), coldFrame0.messages.map { it.id })
            assertEquals(
                "Authoritative full reply with **markdown** and attachments",
                coldFrame0.messages.last().text,
            )
            assertEquals(1, coldFrame0.messages.last().attachments?.size)
            assertEquals("u-2", coldFrame0.newDividerAfterMessageId)
            assertEquals(1, coldFrame0.pendingRequests.size)
            assertEquals("req-7", coldFrame0.pendingRequests.first().requestId)
        } finally {
            prefsScope.cancel()
        }
    }

    @Test
    fun offlinePushPrefetch_preservesPushSeededMessageOnDiskForColdStart() = runBlocking {
        val prefsScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val cacheDir = tempFolder.newFolder("chat-push-offline-cache")
        val nowMs = 1_700_000_000_000L
        try {
            val prefs = AppPrefs(
                dataStore = FakePreferencesDataStore(
                    initial = preferencesOf(stringPreferencesKey("server_url") to "https://host.ts.net"),
                ),
                scope = prefsScope,
            )
            val offlineHttp = OkHttpClient.Builder()
                .addInterceptor { throw IOException("no network") }
                .build()
            val api = PcApiClient(prefs = prefs, okHttpClient = offlineHttp, getRetryBackoffMs = 0L)
            val cache = LocalCache(directory = cacheDir, json = api.json, clockMs = { nowMs })
            val repo = ChatRepository(apiClient = api, localCache = cache, clockMs = { nowMs })

            val payload = ChatPushPayload.fromFcmData(
                mapOf(
                    "id" to "push-offline",
                    "title" to "Gemini",
                    "body" to "Backup succeeded",
                    "chat_event" to "message",
                    "chat_msg_id" to "a-offline-1",
                    "chat_engine" to "gemini",
                    "chat_status" to "done",
                    "chat_created_at" to "500.0",
                    "chat_running" to "0",
                    "chat_text" to "Backup succeeded cleanly on all volumes.",
                ),
            )
            assertNotNull(repo.seedFromPush(payload))
            // Network sync fails offline -> must return null without losing seeded cache
            assertNull(repo.syncFromPush(payload))

            // Cold start reads disk cache written by Stage A seed!
            val coldCache = LocalCache(directory = cacheDir, json = api.json, clockMs = { nowMs + 1_000L })
            val coldRepo = ChatRepository(apiClient = api, localCache = coldCache, clockMs = { nowMs + 1_000L })
            val coldVm = ChatViewModel(repository = coldRepo, appPrefs = prefs)

            assertFalse(coldVm.uiState.value.loadingInitial)
            assertEquals(1, coldVm.uiState.value.messages.size)
            assertEquals("a-offline-1", coldVm.uiState.value.messages.first().id)
            assertEquals("Backup succeeded cleanly on all volumes.", coldVm.uiState.value.messages.first().text)
            assertEquals(ChatEngines.GEMINI, coldVm.uiState.value.engine)
            assertTrue(coldVm.uiState.value.messages.first().pushSeeded)
        } finally {
            prefsScope.cancel()
        }
    }
}
