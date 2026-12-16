package com.neekhar.pccontrol.core.network

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.neekhar.pccontrol.core.storage.AppPrefs
import com.neekhar.pccontrol.feature.agent.AgentSettingsViewModel
import com.neekhar.pccontrol.feature.agent.McpServersViewModel
import com.neekhar.pccontrol.feature.chat.ChatLogic
import com.neekhar.pccontrol.feature.chat.ChatReducer
import com.neekhar.pccontrol.feature.chat.ChatSseEvent
import com.neekhar.pccontrol.feature.chat.ChatUiState
import com.neekhar.pccontrol.feature.tvremote.TvRemoteRepository
import com.neekhar.pccontrol.feature.tvremote.TvSessionFcmTransition
import com.neekhar.pccontrol.feature.tvremote.TvStreamMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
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
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class UnifiedSseMigrationTest {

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

    private fun sseResponse(chain: Interceptor.Chain, body: String): Response =
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .header("Content-Type", "text/event-stream")
            .body(body.toResponseBody("text/event-stream".toMediaType()))
            .build()

    private fun jsonResponse(chain: Interceptor.Chain, body: String, code: Int = 200): Response =
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("OK")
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

    @Test
    fun sseStatusFlowReconnectsAfterFailureAndDeliversEvents() = runBlocking {
        val prefsScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val prefs = AppPrefs(
                dataStore = FakePreferencesDataStore(
                    preferencesOf(stringPreferencesKey("server_url") to "https://host.ts.net"),
                ),
                scope = prefsScope,
            )
            val attempts = AtomicInteger(0)
            val client = PcApiClient(
                prefs = prefs,
                okHttpClient = OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        val n = attempts.incrementAndGet()
                        if (n == 1) {
                            throw IOException("transient drop")
                        }
                        sseResponse(
                            chain,
                            "event: services\ndata: {\"services\":[],\"ts\":123}\n\n",
                        )
                    }
                    .build(),
            )

            val seen = withTimeout(5_000L) {
                client.sseStatusFlow(
                    url = "/pc/api/stream?topics=services",
                    initialRetryMs = 50L,
                    maxRetryMs = 200L,
                ).take(3).toList()
            }

            assertTrue(seen.any { it is SseMessage.Reconnecting })
            assertTrue(seen.any { it is SseMessage.Connected })
            val ev = seen.filterIsInstance<SseMessage.Event>().first()
            assertEquals("services", ev.event.event)
            assertTrue(attempts.get() >= 2)
        } finally {
            prefsScope.cancel()
        }
    }

    @Test
    fun sharedSseEventFlowDeduplicatesUpstreamSocketAcrossCollectors() = runBlocking {
        val prefsScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val prefs = AppPrefs(
                dataStore = FakePreferencesDataStore(
                    preferencesOf(stringPreferencesKey("server_url") to "https://host.ts.net"),
                ),
                scope = prefsScope,
            )
            val connectCount = AtomicInteger(0)
            val client = PcApiClient(
                prefs = prefs,
                okHttpClient = OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        connectCount.incrementAndGet()
                        sseResponse(
                            chain,
                            "event: syncplay\ndata: {\"groups\":[{\"groupId\":\"g1\",\"groupName\":\"Movie Night\"}],\"ts\":1}\n\n",
                        )
                    }
                    .build(),
            )

            val shared = client.sharedSseEventFlow(
                url = "/pc/api/stream?topics=syncplay",
                initialRetryMs = 500L,
            )

            val d1 = async { withTimeout(3_000L) { shared.first() } }
            val d2 = async { withTimeout(3_000L) { shared.first() } }
            val e1 = d1.await()
            val e2 = d2.await()

            assertEquals("syncplay", e1.event)
            assertEquals("syncplay", e2.event)
            assertEquals(1, connectCount.get())
        } finally {
            prefsScope.cancel()
        }
    }

    @Test
    fun tvRemoteRepositoryDecodesProjectorRemoteSseEvents() = runBlocking {
        val prefsScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val prefs = AppPrefs(
                dataStore = FakePreferencesDataStore(
                    preferencesOf(stringPreferencesKey("server_url") to "https://host.ts.net"),
                ),
                scope = prefsScope,
            )
            val client = PcApiClient(
                prefs = prefs,
                okHttpClient = OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        sseResponse(
                            chain,
                            "event: projector_remote\n" +
                                "data: {\"ok\":true,\"paired\":true,\"connected\":true,\"isOn\":true,\"volume\":12,\"currentApp\":\"org.jellyfin.androidtv\"}\n\n",
                        )
                    }
                    .build(),
            )
            val repo = TvRemoteRepository(client)
            val update = withTimeout(3_000L) {
                repo.streamSession().filterIsInstance<TvStreamMessage.ProjectorRemoteUpdate>().first()
            }
            assertTrue(update.status.connected)
            assertEquals(true, update.status.isOn)
            assertEquals(12, update.status.volume)
            assertEquals("org.jellyfin.androidtv", update.status.currentApp)
        } finally {
            prefsScope.cancel()
        }
    }

    @Test
    fun mcpServersViewModelAppliesSseProbeCompletionWithoutPolling() = runBlocking {
        val prefsScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val prefs = AppPrefs(
                dataStore = FakePreferencesDataStore(
                    preferencesOf(stringPreferencesKey("server_url") to "https://host.ts.net"),
                ),
                scope = prefsScope,
            )
            val restGets = AtomicInteger(0)
            val sseConnects = AtomicInteger(0)
            val client = PcApiClient(
                prefs = prefs,
                okHttpClient = OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        val path = chain.request().url.encodedPath
                        when {
                            path == "/pc/api/mcp" -> {
                                restGets.incrementAndGet()
                                jsonResponse(
                                    chain,
                                    """{"servers":[{"name":"apex","enabled":true,"probing":true}],"enabledCount":1,"totalCount":1,"totalEnabledTools":0,"probing":true}""",
                                )
                            }
                            path == "/pc/api/stream" -> {
                                sseConnects.incrementAndGet()
                                sseResponse(
                                    chain,
                                    "event: mcp_servers\ndata: {\"servers\":[{\"name\":\"apex\",\"enabled\":true,\"toolCount\":32,\"probing\":false}],\"enabledCount\":1,\"totalCount\":1,\"totalEnabledTools\":32,\"probing\":false}\n\n",
                                )
                            }
                            else -> jsonResponse(chain, "{}")
                        }
                    }
                    .build(),
            )
            val vm = McpServersViewModel(client)
            vm.load()

            withTimeout(3_000L) {
                while (vm.uiState.value.data?.probing != false || vm.uiState.value.data?.totalEnabledTools != 32) {
                    delay(20L)
                }
            }
            assertEquals(1, restGets.get()) // Initial load only; NO 2s REST polling!
            assertTrue(sseConnects.get() >= 1)
            assertEquals(32, vm.uiState.value.data?.totalEnabledTools)
            assertFalse(vm.uiState.value.data?.probing ?: true)
            vm.onPause()
        } finally {
            prefsScope.cancel()
        }
    }

    @Test
    fun agentSettingsViewModelReceivesLiveAgentAndUsageSseUpdates() = runBlocking {
        val prefsScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val prefs = AppPrefs(
                dataStore = FakePreferencesDataStore(
                    preferencesOf(stringPreferencesKey("server_url") to "https://host.ts.net"),
                ),
                scope = prefsScope,
            )
            val client = PcApiClient(
                prefs = prefs,
                okHttpClient = OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        val path = chain.request().url.encodedPath
                        when (path) {
                            "/pc/api/stream" -> sseResponse(
                                chain,
                                "event: agent\ndata: {\"available\":true,\"engine\":\"codex\",\"codexActive\":true,\"switching\":false}\n\n" +
                                    "event: usage\ndata: {\"stale\":false,\"refreshing\":false,\"ts\":999}\n\n",
                            )
                            "/pc/api/agent" -> jsonResponse(
                                chain,
                                """{"available":true,"engine":"claude","claudeActive":true,"switching":false}""",
                            )
                            "/pc/api/agent/settings" -> jsonResponse(chain, "{}")
                            "/pc/api/agent/usage" -> jsonResponse(
                                chain,
                                """{"stale":true,"refreshing":true,"ts":1}""",
                            )
                            else -> jsonResponse(chain, "{}")
                        }
                    }
                    .build(),
            )
            val vm = AgentSettingsViewModel(api = client, autoLoad = false)
            vm.onScreenResume()

            withTimeout(3_000L) {
                while (vm.uiState.value.agentState?.engine != "codex" || vm.uiState.value.usage?.stale != false) {
                    delay(20L)
                }
            }
            assertEquals("codex", vm.uiState.value.agentState?.engine)
            assertFalse(vm.uiState.value.usageUpdating)
            vm.onScreenPause()
        } finally {
            prefsScope.cancel()
        }
    }

    @Test
    fun parsesChatQueueSseEventAndSnapshotQueuedRunsIntoReducerState() {
        val rawSse =
            "event: snapshot\n" +
                "data: {\"engine\":\"claude\",\"running\":true,\"queued_ids\":[\"u1\"],\"queuedRuns\":[{\"queuedRunId\":\"q-1\",\"text\":\"Follow up 1\"}],\"ts\":100}\n\n" +
                "event: queue\n" +
                "data: {\"threadId\":\"t-1\",\"engine\":\"claude\",\"items\":[{\"queuedRunId\":\"q-2\",\"text\":\"Follow up 2\"}],\"ts\":101}\n\n"

        val parsed = ChatLogic.parseChatSseBlocks(rawSse)
        assertEquals(2, parsed.events.size)

        val snap = parsed.events[0] as ChatSseEvent.Snapshot
        assertEquals(1, snap.queuedRuns?.size)
        assertEquals("q-1", snap.queuedRuns?.first()?.id)
        assertEquals("Follow up 1", snap.queuedRuns?.first()?.text)

        val qEv = parsed.events[1] as ChatSseEvent.Queue
        assertEquals(1, qEv.items.size)
        assertEquals("q-2", qEv.items.first().id)

        val s1 = ChatReducer.onSseEvent(ChatUiState(), snap)
        assertEquals(listOf("q-1"), s1.t3QueuedRuns.map { it.id })

        val s2 = ChatReducer.onSseEvent(s1, qEv)
        assertEquals(listOf("q-2"), s2.t3QueuedRuns.map { it.id })
        assertEquals("Follow up 2", s2.t3QueuedRuns.first().text)
    }

    @Test
    fun parsesDiscreteTvSessionFcmTransitionPayloads() {
        val playing = TvSessionFcmTransition.fromFcmData(
            mapOf(
                "kind" to "tv_session",
                "id" to "tv-session",
                "state" to "playing",
                "session_id" to "sid-42",
                "device_name" to "Lumio Arc 7",
                "item_id" to "ep-99",
                "title" to "Hello, Ms. Cobel",
                "series_name" to "Severance",
                "position_ms" to "125000",
                "duration_ms" to "3000000",
                "playback_rate" to "1.25",
            ),
        )
        assertNotNull(playing)
        assertEquals("playing", playing!!.state)
        assertEquals("sid-42", playing.sessionId)
        assertEquals("Lumio Arc 7", playing.deviceName)
        assertEquals("ep-99", playing.itemId)
        assertEquals(125_000L, playing.positionMs)
        assertEquals(3_000_000L, playing.durationMs)
        assertEquals(1.25f, playing.playbackRate!!, 0.0001f)

        val stopped = TvSessionFcmTransition.fromFcmData(mapOf("state" to "STOPPED"))
        assertNotNull(stopped)
        assertEquals("stopped", stopped!!.state)

        assertNull(TvSessionFcmTransition.fromFcmData(mapOf("kind" to "tv_session")))
    }
}
