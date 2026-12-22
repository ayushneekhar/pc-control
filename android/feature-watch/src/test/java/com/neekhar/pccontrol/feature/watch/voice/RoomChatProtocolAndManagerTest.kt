package com.neekhar.pccontrol.feature.watch.voice

import com.neekhar.pccontrol.core.network.ApiResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class RoomChatProtocolAndManagerTest {

    private class FakeTransport(
        val url: String,
        val callbacks: RoomChannelTransportCallbacks,
    ) : RoomChannelTransport {
        val sentMessages = CopyOnWriteArrayList<String>()
        var closed: Boolean = false
        var closeCode: Int? = null
        var sendReturns: Boolean = true

        override fun send(text: String): Boolean {
            if (!sendReturns) return false
            sentMessages.add(text)
            return true
        }

        override fun close(code: Int, reason: String?) {
            closed = true
            closeCode = code
        }

        fun receiveServerJson(json: String) {
            callbacks.onMessage(json)
        }

        fun simulateDrop(code: Int? = 1006, reason: String? = "Connection lost") {
            callbacks.onClosed(code, reason)
        }
    }

    private class FakeTransportFactory : RoomChannelTransportFactory {
        val transports = CopyOnWriteArrayList<FakeTransport>()

        val latest: FakeTransport?
            get() = transports.lastOrNull()

        override fun connect(url: String, callbacks: RoomChannelTransportCallbacks): RoomChannelTransport {
            val t = FakeTransport(url, callbacks)
            transports.add(t)
            callbacks.onOpen()
            return t
        }
    }

    // ------------------------------------------------------------------ Protocol tests

    @Test
    fun `normalizeChatText collapses whitespace, strips control chars, and caps at 500 code points`() {
        assertNull(RoomChatProtocol.normalizeChatText(null))
        assertNull(RoomChatProtocol.normalizeChatText("   \n\t\r  "))
        assertNull(RoomChatProtocol.normalizeChatText("\u0000\u0007\u001F"))
        assertEquals(
            "Wait pause that scene!",
            RoomChatProtocol.normalizeChatText("  Wait\n\tpause   that\u0007 scene!  "),
        )

        val overLimit = "a".repeat(520)
        val normalized = RoomChatProtocol.normalizeChatText(overLimit)
        assertNotNull(normalized)
        assertEquals(500, normalized!!.length)

        // Multi-unit emoji (surrogate pairs) count as single Unicode code points
        val emojis = "\uD83D\uDE02".repeat(505)
        val cappedEmojis = RoomChatProtocol.normalizeChatText(emojis)!!
        assertEquals(500, cappedEmojis.codePointCount(0, cappedEmojis.length))
    }

    @Test
    fun `deriveRoomChannelBaseUrl derives companion server room ws from voice or jellyfin URL`() {
        assertEquals(
            "wss://laptop.tail.ts.net:8925/api/room/ws",
            RoomChatProtocol.deriveRoomChannelBaseUrl(
                jellyfinUrl = "https://laptop.tail.ts.net:8920",
                explicitVoiceUrl = "wss://laptop.tail.ts.net:8925/api/voice/ws",
            ),
        )
        assertEquals(
            "wss://custom.tail.ts.net:9999/api/room/ws",
            RoomChatProtocol.deriveRoomChannelBaseUrl(
                jellyfinUrl = "https://laptop.tail.ts.net:8920",
                explicitVoiceUrl = "wss://custom.tail.ts.net:9999/voice",
            ),
        )
        assertEquals(
            "ws://127.0.0.1:8925/api/room/ws",
            RoomChatProtocol.deriveRoomChannelBaseUrl(
                jellyfinUrl = "http://127.0.0.1:8096",
                explicitVoiceUrl = "",
            ),
        )
        assertEquals(
            "wss://explicit.tail.ts.net:8925/api/room/ws",
            RoomChatProtocol.deriveRoomChannelBaseUrl(
                jellyfinUrl = "https://laptop.tail.ts.net:8920",
                explicitVoiceUrl = "wss://other:8925/api/voice/ws",
                explicitRoomUrl = "https://explicit.tail.ts.net:8925/api/room/ws",
            ),
        )
    }

    @Test
    fun `buildRoomChannelWebSocketUrl includes roomId, token, deviceName, and valid clientId`() {
        val url = RoomChatProtocol.buildRoomChannelWebSocketUrl(
            baseRoomUrl = "wss://laptop.tail.ts.net:8925/api/room/ws",
            roomId = "grp-42",
            token = "tok+1/2",
            deviceName = "Galaxy S23",
            clientId = "pcc-client-12345678",
        )
        assertEquals(
            "wss://laptop.tail.ts.net:8925/api/room/ws?roomId=grp-42&token=tok%2B1%2F2&deviceName=Galaxy%20S23&clientId=pcc-client-12345678",
            url,
        )

        // Invalid clientId (too short) is omitted cleanly
        val noClientUrl = RoomChatProtocol.buildRoomChannelWebSocketUrl(
            baseRoomUrl = "wss://laptop.tail.ts.net:8925/api/room/ws",
            roomId = "grp-42",
            token = "tok",
            deviceName = "Android",
            clientId = "short",
        )
        assertFalse(noClientUrl.contains("clientId="))
    }

    @Test
    fun `parses and encodes all room channel server and client wire messages`() {
        val welcome = RoomChatProtocol.parseServerMessage(
            """{"type":"welcome","peerId":"peer-1","roomId":"grp-1"}""",
        ) as RoomChannelServerMessage.Welcome
        assertEquals("peer-1", welcome.peerId)
        assertEquals("grp-1", welcome.roomId)

        val chat = RoomChatProtocol.parseServerMessage(
            """{"type":"chat","id":"msg-9","peerId":"peer-2","userId":"u-amrita","userName":"amrita","text":"  Hello!\nWorld ","sentAt":"2026-12-22T10:30:00Z","clientMsgId":"cm-1"}""",
        ) as RoomChannelServerMessage.Chat
        assertEquals("msg-9", chat.id)
        assertEquals("amrita", chat.userName)
        assertEquals("Hello! World", chat.text)
        assertEquals("cm-1", chat.clientMsgId)

        val ack = RoomChatProtocol.parseServerMessage(
            """{"type":"chat-ack","clientMsgId":"cm-1","id":"msg-9","sentAt":"2026-12-22T10:30:01Z"}""",
        ) as RoomChannelServerMessage.ChatAck
        assertEquals("cm-1", ack.clientMsgId)
        assertEquals("msg-9", ack.id)

        val reactionById = RoomChatProtocol.parseServerMessage(
            """{"type":"reaction","peerId":"peer-2","userId":"u2","userName":"amrita","reactionId":"fire","emoji":"🔥","sentAt":"2026-12-22T10:31:00Z"}""",
        ) as RoomChannelServerMessage.Reaction
        assertEquals(RoomReactionId.FIRE, reactionById.reactionId)
        assertEquals("🔥", reactionById.emoji)
        assertEquals("Fire", reactionById.label)

        // Heart emoji without variation selector still resolves to HEART preset
        val reactionByEmoji = RoomChatProtocol.parseServerMessage(
            """{"type":"reaction","peerId":"peer-2","userId":"u2","userName":"amrita","emoji":"❤","sentAt":"2026-12-22T10:31:05Z"}""",
        ) as RoomChannelServerMessage.Reaction
        assertEquals(RoomReactionId.HEART, reactionByEmoji.reactionId)
        assertEquals("Love", reactionByEmoji.label)

        val err = RoomChatProtocol.parseServerMessage(
            """{"type":"error","message":"Chat rate limit exceeded","clientMsgId":"cm-2"}""",
        ) as RoomChannelServerMessage.Error
        assertEquals("Chat rate limit exceeded", err.message)
        assertEquals("cm-2", err.clientMsgId)

        assertEquals(RoomChannelServerMessage.Pong, RoomChatProtocol.parseServerMessage("""{"type":"pong"}"""))
        assertNull(RoomChatProtocol.parseServerMessage("""{"type":"unknown"}"""))
        assertNull(RoomChatProtocol.parseServerMessage("not-json"))

        val encodedChat = RoomChatProtocol.encodeChatMessage("Hi there", "cm-99")
        assertTrue(encodedChat.contains("\"type\":\"chat\""))
        assertTrue(encodedChat.contains("\"text\":\"Hi there\""))
        assertTrue(encodedChat.contains("\"clientMsgId\":\"cm-99\""))

        val encodedReaction = RoomChatProtocol.encodeReactionMessage(RoomReactionId.LAUGH)
        assertTrue(encodedReaction.contains("\"type\":\"reaction\""))
        assertTrue(encodedReaction.contains("\"reactionId\":\"laugh\""))
        assertTrue(encodedReaction.contains("\"emoji\":\"😂\""))

        assertEquals("""{"type":"ping"}""", RoomChatProtocol.encodePingMessage())

        assertEquals(
            "10:30",
            RoomChatProtocol.formatChatTime("2026-12-22T10:30:00Z", is24Hour = true, zoneId = ZoneOffset.UTC),
        )
    }

    // ------------------------------------------------------------------ Manager tests

    @Test
    fun `manager sends chat with optimistic status, handles ack, dedupes clientMsgId and serverId`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val factory = FakeTransportFactory()
        val msgIdCounter = AtomicInteger(0)

        val manager = RoomChatManager(
            scope = backgroundScope,
            bootstrapProvider = {
                ApiResult.Success(
                    RoomChannelBootstrap(
                        roomChannelBaseUrl = "wss://laptop.tail.ts.net:8925/api/room/ws",
                        accessToken = "jf-token",
                        userName = "ayush",
                        deviceName = "Pixel",
                        clientId = "pcc-test-client-001",
                    ),
                )
            },
            transportFactory = factory,
            ioDispatcher = dispatcher,
            pingIntervalMs = 0L,
            ackTimeoutMs = 8_000L,
            previewDurationMs = 4_000L,
            nowIsoProvider = { "2026-12-22T10:00:00Z" },
            clientMsgIdGenerator = { "cm-${msgIdCounter.incrementAndGet()}" },
        )

        manager.setRoomSource(RoomChatManager.SOURCE_TV_REMOTE, "grp-1", "Movie Night")
        runCurrent()

        val ws = factory.latest!!
        assertTrue(ws.url.contains("roomId=grp-1"))
        assertTrue(ws.url.contains("clientId=pcc-test-client-001"))
        assertEquals(RoomChannelStatus.CONNECTING, manager.state.value.status)

        // Cannot send before welcome
        assertFalse(manager.sendMessage("too early"))

        ws.receiveServerJson("""{"type":"welcome","peerId":"peer-ayush","roomId":"grp-1"}""")
        assertEquals(RoomChannelStatus.CONNECTED, manager.state.value.status)
        assertEquals("peer-ayush", manager.state.value.myPeerId)

        // Send message -> optimistic SENDING
        assertTrue(manager.sendMessage("Wait pause!"))
        assertEquals(1, ws.sentMessages.size)
        val firstEntry = manager.state.value.entries.single() as RoomChatEntry.Message
        assertTrue(firstEntry.fromSelf)
        assertEquals("Ayush", firstEntry.userName)
        assertEquals("Wait pause!", firstEntry.text)
        assertEquals(RoomChatDeliveryStatus.SENDING, firstEntry.status)
        assertEquals("cm-1", firstEntry.clientMsgId)

        // Receive chat-ack -> transitions to SENT
        ws.receiveServerJson("""{"type":"chat-ack","clientMsgId":"cm-1","id":"srv-100","sentAt":"2026-12-22T10:00:01Z"}""")
        val acked = manager.state.value.entries.single() as RoomChatEntry.Message
        assertEquals(RoomChatDeliveryStatus.SENT, acked.status)
        assertEquals("srv-100", acked.serverId)

        // Echo with same clientMsgId is deduplicated (no duplicate bubble, no unread bump)
        ws.receiveServerJson(
            """{"type":"chat","id":"srv-100","peerId":"peer-other","userId":"u-ayush","userName":"ayush","text":"Wait pause!","sentAt":"2026-12-22T10:00:01Z","clientMsgId":"cm-1"}""",
        )
        assertEquals(1, manager.state.value.entries.size)
        assertEquals(0, manager.state.value.unreadCount)

        // Incoming partner chat -> appended, serverId duplicate ignored
        ws.receiveServerJson(
            """{"type":"chat","id":"srv-200","peerId":"peer-amrita","userId":"u-amrita","userName":"amrita","text":"Paused!","sentAt":"2026-12-22T10:00:05Z"}""",
        )
        ws.receiveServerJson(
            """{"type":"chat","id":"srv-200","peerId":"peer-amrita","userId":"u-amrita","userName":"amrita","text":"Paused!","sentAt":"2026-12-22T10:00:05Z"}""",
        )
        assertEquals(2, manager.state.value.entries.size)
        val partnerMsg = manager.state.value.entries[1] as RoomChatEntry.Message
        assertFalse(partnerMsg.fromSelf)
        assertEquals("Amrita", partnerMsg.userName)
        assertEquals("Paused!", partnerMsg.text)
        assertEquals(1, manager.state.value.unreadCount)

        // Send a second message and let ACK time out -> FAILED
        assertTrue(manager.sendMessage("Are you there?"))
        val sendingSecond = manager.state.value.entries.last() as RoomChatEntry.Message
        assertEquals(RoomChatDeliveryStatus.SENDING, sendingSecond.status)

        advanceTimeBy(8_001L)
        runCurrent()
        val failedSecond = manager.state.value.entries.last() as RoomChatEntry.Message
        assertEquals(RoomChatDeliveryStatus.FAILED, failedSecond.status)
    }

    @Test
    fun `unread count and transient previews track closed vs open sheet state and reactions`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val factory = FakeTransportFactory()

        val manager = RoomChatManager(
            scope = backgroundScope,
            bootstrapProvider = {
                ApiResult.Success(
                    RoomChannelBootstrap(
                        roomChannelBaseUrl = "wss://laptop.tail.ts.net:8925/api/room/ws",
                        accessToken = "tok",
                        userName = "ayush",
                        deviceName = "Pixel",
                        clientId = "pcc-client-unread1",
                    ),
                )
            },
            transportFactory = factory,
            ioDispatcher = dispatcher,
            pingIntervalMs = 0L,
            previewDurationMs = 3_500L,
        )

        manager.setRoomSource(RoomChatManager.SOURCE_TV_REMOTE, "grp-1", "Severance")
        runCurrent()
        val ws = factory.latest!!
        ws.receiveServerJson("""{"type":"welcome","peerId":"p1","roomId":"grp-1"}""")

        // Sheet is closed: incoming partner chat increments unread and sets preview
        ws.receiveServerJson(
            """{"type":"chat","id":"m1","peerId":"p2","userId":"u2","userName":"amrita","text":"Whoa plot twist","sentAt":"2026-12-22T10:10:00Z"}""",
        )
        assertEquals(1, manager.state.value.unreadCount)
        assertEquals("Amrita", manager.state.value.transientPreview?.senderName)
        assertEquals("Whoa plot twist", manager.state.value.transientPreview?.text)
        assertFalse(manager.state.value.transientPreview!!.isReaction)

        // Incoming partner reaction sets reaction preview without inflating message unread count
        ws.receiveServerJson(
            """{"type":"reaction","peerId":"p2","userId":"u2","userName":"amrita","reactionId":"wow","emoji":"😮","sentAt":"2026-12-22T10:10:02Z"}""",
        )
        assertEquals(1, manager.state.value.unreadCount)
        assertTrue(manager.state.value.transientPreview!!.isReaction)
        assertEquals("😮", manager.state.value.transientPreview?.emoji)

        // Preview auto-dismisses after previewDurationMs
        advanceTimeBy(3_600L)
        runCurrent()
        assertNull(manager.state.value.transientPreview)

        // Opening sheet resets unread count and suppresses further increments
        manager.setChatOpen(true)
        assertEquals(0, manager.state.value.unreadCount)
        assertTrue(manager.state.value.isOpen)

        ws.receiveServerJson(
            """{"type":"chat","id":"m2","peerId":"p2","userId":"u2","userName":"amrita","text":"Right??","sentAt":"2026-12-22T10:10:10Z"}""",
        )
        assertEquals(0, manager.state.value.unreadCount)
        assertNull(manager.state.value.transientPreview)

        // Closing sheet resumes unread counting
        manager.setChatOpen(false)
        ws.receiveServerJson(
            """{"type":"chat","id":"m3","peerId":"p2","userId":"u2","userName":"amrita","text":"Next ep!","sentAt":"2026-12-22T10:10:20Z"}""",
        )
        assertEquals(1, manager.state.value.unreadCount)
        assertEquals("Next ep!", manager.state.value.transientPreview?.text)

        // Sending quick reaction appends local reaction entry and sends wire JSON
        assertTrue(manager.sendReaction(RoomReactionId.FIRE))
        val lastEntry = manager.state.value.entries.last() as RoomChatEntry.Reaction
        assertTrue(lastEntry.fromSelf)
        assertEquals(RoomReactionId.FIRE, lastEntry.reactionId)
        assertTrue(ws.sentMessages.last().contains("\"reactionId\":\"fire\""))
    }

    @Test
    fun `reconnect backoff, auth refresh on 401, source priority, and clean disconnect`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val factory = FakeTransportFactory()
        val forceRefreshCalls = CopyOnWriteArrayList<Boolean>()

        val manager = RoomChatManager(
            scope = backgroundScope,
            bootstrapProvider = { forceRefresh ->
                forceRefreshCalls.add(forceRefresh)
                ApiResult.Success(
                    RoomChannelBootstrap(
                        roomChannelBaseUrl = "wss://laptop.tail.ts.net:8925/api/room/ws",
                        accessToken = if (forceRefresh) "fresh-token" else "initial-token",
                        userName = "ayush",
                        deviceName = "Pixel",
                        clientId = "pcc-client-reconn1",
                    ),
                )
            },
            transportFactory = factory,
            ioDispatcher = dispatcher,
            reconnectDelaysMs = listOf(1_000L, 2_000L, 5_000L),
            pingIntervalMs = 0L,
        )

        manager.setRoomSource(RoomChatManager.SOURCE_TV_REMOTE, "grp-tv", "TV Room")
        runCurrent()
        assertEquals(1, factory.transports.size)
        assertEquals(listOf(false), forceRefreshCalls)

        val ws1 = factory.transports[0]
        ws1.receiveServerJson("""{"type":"welcome","peerId":"p1","roomId":"grp-tv"}""")
        assertEquals(RoomChannelStatus.CONNECTED, manager.state.value.status)

        // Drop with 401 -> transitions to RECONNECTING, waits 1000ms, refreshes token
        ws1.simulateDrop(code = 401, reason = "Unauthorized")
        runCurrent()
        assertEquals(RoomChannelStatus.RECONNECTING, manager.state.value.status)
        assertEquals(1, factory.transports.size)

        advanceTimeBy(999L)
        runCurrent()
        assertEquals(1, factory.transports.size)

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(2, factory.transports.size)
        assertEquals(listOf(false, true), forceRefreshCalls)
        assertTrue(factory.transports[1].url.contains("token=fresh-token"))

        // Second drop before welcome -> uses next backoff slot (2000ms)
        factory.transports[1].simulateDrop(code = 1006, reason = "Network drop")
        runCurrent()
        assertEquals(RoomChannelStatus.RECONNECTING, manager.state.value.status)

        advanceTimeBy(1_999L)
        runCurrent()
        assertEquals(2, factory.transports.size)

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(3, factory.transports.size)
        factory.transports[2].receiveServerJson("""{"type":"welcome","peerId":"p3","roomId":"grp-tv"}""")
        assertEquals(RoomChannelStatus.CONNECTED, manager.state.value.status)

        // Phone player source takes priority over TV remote source and resets history for the new room
        manager.setRoomSource(RoomChatManager.SOURCE_PHONE_PLAYER, "grp-phone", "Phone Room")
        runCurrent()
        assertEquals("grp-phone", manager.state.value.roomId)
        assertEquals("Phone Room", manager.state.value.roomName)
        assertEquals(4, factory.transports.size)
        assertTrue(factory.transports[2].closed)

        // Clearing phone player falls back to TV remote source
        manager.setRoomSource(RoomChatManager.SOURCE_PHONE_PLAYER, null)
        runCurrent()
        assertEquals("grp-tv", manager.state.value.roomId)
        assertEquals(5, factory.transports.size)

        // Clearing TV remote disconnects cleanly to IDLE
        manager.setRoomSource(RoomChatManager.SOURCE_TV_REMOTE, null)
        runCurrent()
        assertEquals(RoomChannelStatus.IDLE, manager.state.value.status)
        assertNull(manager.state.value.roomId)
        assertTrue(factory.transports[4].closed)
    }
}
