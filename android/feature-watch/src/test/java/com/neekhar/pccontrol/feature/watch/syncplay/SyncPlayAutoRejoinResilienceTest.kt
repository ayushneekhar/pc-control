package com.neekhar.pccontrol.feature.watch.syncplay

import com.neekhar.pccontrol.core.network.ApiResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class SyncPlayAutoRejoinResilienceTest {

    private data class ReadyCall(
        val whenUtc: String,
        val positionTicks: Long,
        val isPlaying: Boolean,
        val playlistItemId: String,
    )

    private class FakeSyncPlayTransport(
        private val nowServerMs: () -> Long,
        private val nowMonoMs: () -> Long,
    ) : SyncPlayTransport {
        private val _wsEvents = MutableSharedFlow<SyncPlayWsEvent>(extraBufferCapacity = 64)
        override val wsEvents: SharedFlow<SyncPlayWsEvent> = _wsEvents.asSharedFlow()

        override var session: SyncPlaySessionBootstrapResponse? = null
        override var isWebSocketConnected: Boolean = true

        var wsConnectResult: Boolean = true
        var groupsResponse: SyncPlayHttpResult<List<JfGroupInfoDto>> = SyncPlayHttpResult.Ok(emptyList())
        var joinFailuresRemaining: Int = 0
        var joinErrorCode: Int = 0
        var triggerReconnectCount: Int = 0

        val joinCalls = CopyOnWriteArrayList<String>()
        val leaveCalls = AtomicInteger(0)
        val readyCalls = CopyOnWriteArrayList<ReadyCall>()
        val bufferingCalls = AtomicInteger(0)

        fun emitWs(event: SyncPlayWsEvent) {
            _wsEvents.tryEmit(event)
        }

        override fun updateSession(newSession: SyncPlaySessionBootstrapResponse) {
            session = newSession
        }

        override suspend fun ensureWebSocketConnected(timeoutMs: Long): Boolean {
            isWebSocketConnected = wsConnectResult
            return wsConnectResult
        }

        override fun triggerImmediateReconnect() {
            triggerReconnectCount += 1
        }

        override fun disconnectWebSocket() {
            isWebSocketConnected = false
            _wsEvents.tryEmit(SyncPlayWsEvent.Disconnected)
        }

        override suspend fun measureUtcTime(): SyncPlayHttpResult<TimeSyncSample> {
            val mono = nowMonoMs()
            val srv = nowServerMs()
            return SyncPlayHttpResult.Ok(
                TimeSyncSample(
                    t0MonoMs = mono,
                    t1ServerMs = srv,
                    t2ServerMs = srv,
                    t3MonoMs = mono,
                ),
            )
        }

        override suspend fun listGroups(): SyncPlayHttpResult<List<JfGroupInfoDto>> = groupsResponse

        override suspend fun newGroup(groupName: String): SyncPlayHttpResult<JfGroupInfoDto> =
            SyncPlayHttpResult.Ok(
                JfGroupInfoDto(
                    groupId = "grp-new",
                    groupName = groupName,
                    state = "Idle",
                    participants = listOf("ayush"),
                ),
            )

        override suspend fun joinGroup(groupId: String): SyncPlayHttpResult<Unit> {
            joinCalls.add(groupId)
            if (joinFailuresRemaining > 0) {
                joinFailuresRemaining -= 1
                return SyncPlayHttpResult.Err(joinErrorCode, "Network error")
            }
            return SyncPlayHttpResult.Ok(Unit)
        }

        override suspend fun leaveGroup(): SyncPlayHttpResult<Unit> {
            leaveCalls.incrementAndGet()
            return SyncPlayHttpResult.Ok(Unit)
        }

        override suspend fun setNewQueue(
            itemIds: List<String>,
            playingItemPosition: Int,
            startPositionTicks: Long,
        ): SyncPlayHttpResult<Unit> = SyncPlayHttpResult.Ok(Unit)

        override suspend fun reportReady(
            whenUtc: String,
            positionTicks: Long,
            isPlaying: Boolean,
            playlistItemId: String,
        ): SyncPlayHttpResult<Unit> {
            readyCalls.add(ReadyCall(whenUtc, positionTicks, isPlaying, playlistItemId))
            return SyncPlayHttpResult.Ok(Unit)
        }

        override suspend fun reportBuffering(
            whenUtc: String,
            positionTicks: Long,
            isPlaying: Boolean,
            playlistItemId: String,
        ): SyncPlayHttpResult<Unit> {
            bufferingCalls.incrementAndGet()
            return SyncPlayHttpResult.Ok(Unit)
        }

        override suspend fun pause(): SyncPlayHttpResult<Unit> = SyncPlayHttpResult.Ok(Unit)
        override suspend fun unpause(): SyncPlayHttpResult<Unit> = SyncPlayHttpResult.Ok(Unit)
        override suspend fun seek(positionTicks: Long): SyncPlayHttpResult<Unit> = SyncPlayHttpResult.Ok(Unit)
        override suspend fun ping(pingMs: Long): SyncPlayHttpResult<Unit> = SyncPlayHttpResult.Ok(Unit)
        override suspend fun reportSessionPlaying(request: JfSessionPlayingRequest): SyncPlayHttpResult<Unit> =
            SyncPlayHttpResult.Ok(Unit)
        override suspend fun reportSessionStopped(request: JfSessionPlayingRequest): SyncPlayHttpResult<Unit> =
            SyncPlayHttpResult.Ok(Unit)
    }

    private suspend fun waitUntil(timeoutMs: Long = 2_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            delay(15L)
        }
        assertTrue("Condition did not become true within ${timeoutMs}ms", predicate())
    }

    private fun testSession(): SyncPlaySessionBootstrapResponse = SyncPlaySessionBootstrapResponse(
        jellyfinUrl = "https://jellyfin.ts.net:8920",
        accessToken = "tok-1",
        userId = "u1",
        userName = "ayush",
        deviceId = "dev-1",
        deviceName = "Pixel",
    )

    @Test
    fun `flaky network NotInGroup and WS reconnect keep room sticky and silently rejoin with backoff`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            var serverMs = 1_700_000_000_000L
            var monoMs = 10_000L
            val transport = FakeSyncPlayTransport(nowServerMs = { serverMs }, nowMonoMs = { monoMs })
            val activeGroup = JfGroupInfoDto(
                groupId = "grp-movie",
                groupName = "Movie Night",
                state = "Playing",
                participants = listOf("amrita"),
            )
            transport.groupsResponse = SyncPlayHttpResult.Ok(listOf(activeGroup))

            val toasts = CopyOnWriteArrayList<String>()
            val manager = SyncPlayManager(
                scope = scope,
                client = transport,
                bootstrapSession = { ApiResult.Success(testSession(), 200) },
                fetchEnrichedGroups = { ApiResult.Success(SyncPlayGroupsResponse(), 200) },
                onToast = { toasts.add(it) },
                monoClockMs = { monoMs },
                timeSync = SyncPlayTimeSyncEstimator(monoClockMs = { monoMs }, wallClockMs = { serverMs }),
                rejoinInitialBackoffMs = 20L,
                rejoinMaxBackoffMs = 60L,
            )
            manager.updateLoadedItem("item-abc", "item-abc")

            // Initial join succeeds
            manager.joinGroup("grp-movie")
            waitUntil { manager.state.value.joined && manager.state.value.connectionStatus == SyncPlayConnectionStatus.CONNECTED }
            assertEquals(1, transport.joinCalls.size)

            // Network drops: WS emits Reconnecting -> must stay joined with "Reconnecting…" chip
            transport.isWebSocketConnected = false
            transport.emitWs(SyncPlayWsEvent.Reconnecting(attempt = 1, reason = "timeout"))
            waitUntil { manager.state.value.connectionStatus == SyncPlayConnectionStatus.RECONNECTING }
            assertTrue(manager.state.value.joined)
            assertEquals("grp-movie", manager.state.value.groupId)
            assertEquals("Reconnecting…", manager.state.value.statusChip?.label)

            // Server sends NotInGroup after blip -> must NOT boot user out, must auto-rejoin even after transient join failure
            transport.joinFailuresRemaining = 1
            transport.joinErrorCode = 0
            transport.isWebSocketConnected = true
            transport.emitWs(SyncPlayWsEvent.Message(SyncPlayWsMessage.NotInGroup("grp-movie")))

            waitUntil {
                transport.joinCalls.size >= 3 &&
                    manager.state.value.connectionStatus == SyncPlayConnectionStatus.CONNECTED
            }
            assertTrue(manager.state.value.joined)
            assertEquals("grp-movie", manager.state.value.groupId)
            // Must NOT spam "Joined Watch together" toast on silent rejoin (only initial join toasted)
            assertEquals(1, toasts.count { it == "Joined Watch together" })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `silent rejoin into playing room seeks locally to live estimated position before Ready without Pause or Buffering`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val serverMs = 1_700_000_020_000L // 20s after LastUpdate
            val lastUpdateIso = Instant.ofEpochMilli(serverMs - 20_000L).toString()
            val monoMs = 50_000L
            val transport = FakeSyncPlayTransport(nowServerMs = { serverMs }, nowMonoMs = { monoMs })
            transport.groupsResponse = SyncPlayHttpResult.Ok(
                listOf(
                    JfGroupInfoDto(
                        groupId = "grp-live",
                        groupName = "Amrita's group",
                        state = "Playing",
                        participants = listOf("amrita", "ayush"),
                    ),
                ),
            )

            val commands = CopyOnWriteArrayList<SyncPlayPlayerCommand>()
            val manager = SyncPlayManager(
                scope = scope,
                client = transport,
                bootstrapSession = { ApiResult.Success(testSession(), 200) },
                fetchEnrichedGroups = { ApiResult.Success(SyncPlayGroupsResponse(), 200) },
                monoClockMs = { monoMs },
                timeSync = SyncPlayTimeSyncEstimator(monoClockMs = { monoMs }, wallClockMs = { serverMs }),
                rejoinInitialBackoffMs = 10L,
                rejoinMaxBackoffMs = 40L,
            )
            val collectJob = scope.launch {
                manager.commands.collect { commands.add(it) }
            }

            // Local downloaded file already loaded & ready at 100s
            manager.updateLoadedItem("ce65ac9352321fb62072d8f6e4b45b32", "ce65ac9352321fb62072d8f6e4b45b32")
            manager.onExoStateChanged(isReady = true, isBuffering = false, isPlaying = true, positionMs = 100_000L)

            manager.joinGroup("grp-live")
            waitUntil { manager.state.value.joined && manager.state.value.connectionStatus == SyncPlayConnectionStatus.CONNECTED }

            // Simulate blip + WS reconnect -> triggers silent rejoin
            transport.emitWs(SyncPlayWsEvent.Reconnecting(1, "blip"))
            waitUntil { manager.state.value.connectionStatus == SyncPlayConnectionStatus.RECONNECTING }

            // Even if local player briefly buffers during blip, must NOT report Buffering to room
            manager.onExoStateChanged(isReady = false, isBuffering = true, isPlaying = false, positionMs = 100_000L)
            delay(300L)
            assertEquals(0, transport.bufferingCalls.get())

            // Reconnect comes back & local file is ready
            manager.onExoStateChanged(isReady = true, isBuffering = false, isPlaying = true, positionMs = 100_000L)
            transport.emitWs(SyncPlayWsEvent.Connected(isReconnect = true))
            waitUntil { transport.joinCalls.size >= 2 && manager.state.value.connectionStatus == SyncPlayConnectionStatus.CONNECTED }

            // Jellyfin sends PlayQueue: StartPositionTicks = 100s at LastUpdate (20s ago) => live estimated position = 120s!
            commands.clear()
            transport.readyCalls.clear()
            transport.emitWs(
                SyncPlayWsEvent.Message(
                    SyncPlayWsMessage.PlayQueue(
                        groupId = "grp-live",
                        queue = JfPlayQueueUpdate(
                            reason = "NewPlaylist",
                            lastUpdate = lastUpdateIso,
                            playlist = listOf(
                                JfQueueItem(
                                    itemId = "ce65ac9352321fb62072d8f6e4b45b32",
                                    playlistItemId = "pl-1",
                                ),
                            ),
                            playingItemIndex = 0,
                            startPositionTicks = 100_000L * 10_000L,
                            isPlaying = true,
                        ),
                    ),
                ),
            )

            // Expect smooth LocalCatchUpSeek(120_000ms, ensurePlaying = true) — NEVER SeekAndPause or PauseAt!
            waitUntil { commands.any { it is SyncPlayPlayerCommand.LocalCatchUpSeek } }
            val catchUp = commands.filterIsInstance<SyncPlayPlayerCommand.LocalCatchUpSeek>().last()
            assertTrue("Expected ~120000ms, got ${catchUp.positionMs}", catchUp.positionMs in 119_900L..120_100L)
            assertTrue(catchUp.ensurePlaying)
            assertTrue(commands.none { it is SyncPlayPlayerCommand.SeekAndPause })
            assertTrue(commands.none { it is SyncPlayPlayerCommand.PauseAt })

            // Once local seek settles, Ready is sent with isPlaying = true and the seeked 120s position
            manager.onProgrammaticSeekApplied(isReady = true, positionMs = 120_000L)
            waitUntil { transport.readyCalls.isNotEmpty() }
            val ready = transport.readyCalls.last()
            assertTrue(ready.isPlaying)
            assertEquals(120_000L * 10_000L, ready.positionTicks)
            assertEquals("pl-1", ready.playlistItemId)
            assertEquals(0, transport.bufferingCalls.get())

            collectJob.cancel()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `intentional leaveGroup clears sticky room and stops auto-rejoin`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val serverMs = 1_700_000_000_000L
            val monoMs = 1_000L
            val transport = FakeSyncPlayTransport(nowServerMs = { serverMs }, nowMonoMs = { monoMs })
            transport.groupsResponse = SyncPlayHttpResult.Ok(
                listOf(JfGroupInfoDto(groupId = "grp-leave", groupName = "Room", state = "Playing")),
            )
            val manager = SyncPlayManager(
                scope = scope,
                client = transport,
                bootstrapSession = { ApiResult.Success(testSession(), 200) },
                fetchEnrichedGroups = { ApiResult.Success(SyncPlayGroupsResponse(), 200) },
                monoClockMs = { monoMs },
                timeSync = SyncPlayTimeSyncEstimator(monoClockMs = { monoMs }, wallClockMs = { serverMs }),
                rejoinInitialBackoffMs = 10L,
                rejoinMaxBackoffMs = 30L,
            )

            manager.joinGroup("grp-leave")
            waitUntil { manager.state.value.joined }
            val joinsBeforeLeave = transport.joinCalls.size

            manager.leaveGroup(disconnectSocket = true, showLeaveToast = false)
            assertFalse(manager.state.value.joined)
            assertNull(manager.state.value.groupId)
            assertEquals(SyncPlayConnectionStatus.DISCONNECTED, manager.state.value.connectionStatus)

            // Subsequent disconnects / network-available events must NOT rejoin after explicit Leave
            transport.emitWs(SyncPlayWsEvent.Message(SyncPlayWsMessage.NotInGroup("grp-leave")))
            manager.onNetworkAvailable()
            delay(100L)
            assertFalse(manager.state.value.joined)
            assertEquals(joinsBeforeLeave, transport.joinCalls.size)
        } finally {
            scope.cancel()
        }
    }
}
