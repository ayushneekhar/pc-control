package com.neekhar.pccontrol.feature.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatMotionTest {

    private fun userMsg(
        id: String,
        createdAt: Double,
        clientId: String? = null,
        optimistic: Boolean = false,
    ) = ChatMessage(
        id = id,
        role = ChatRoles.USER,
        text = "msg $id",
        createdAt = createdAt,
        clientId = clientId,
        optimistic = optimistic,
    )

    private fun assistantMsg(
        id: String,
        createdAt: Double,
    ) = ChatMessage(
        id = id,
        role = ChatRoles.ASSISTANT,
        text = "reply $id",
        createdAt = createdAt,
    )

    @Test
    fun `initial history never animates when loaded from cache or network`() {
        val tracker = ChatMessageEntranceTracker()
        val history = listOf(
            userMsg("u1", 10.0),
            assistantMsg("a1", 11.0),
            userMsg("u2", 12.0),
        )

        // Initial empty loading frame does not prematurely seed
        tracker.sync(emptyList(), loadingInitial = true, nowMs = 1_000L)
        // First real batch seeds history without marking any item for entrance
        tracker.sync(history, loadingInitial = false, nowMs = 1_100L)

        for (m in history) {
            val key = ChatLogic.getChatMessageKey(m)
            assertFalse("History message $key should not animate", tracker.claimEntrance(key, nowMs = 1_110L))
        }
    }

    @Test
    fun `newly sent optimistic user bubble animates once and never replays on confirm or scroll`() {
        val tracker = ChatMessageEntranceTracker()
        val history = listOf(userMsg("u1", 10.0), assistantMsg("a1", 11.0))
        tracker.sync(history, loadingInitial = false, nowMs = 1_000L)

        val optUser = userMsg("opt-u-c1", 20.0, clientId = "c1", optimistic = true)
        val key = ChatLogic.getChatMessageKey(optUser)
        tracker.sync(history + optUser, loadingInitial = false, nowMs = 2_000L)

        assertTrue(tracker.hasPendingEntrance(key))
        assertTrue(tracker.claimEntrance(key, nowMs = 2_016L))
        // Re-claiming after scrolling off/on screen must not replay
        assertFalse(tracker.claimEntrance(key, nowMs = 2_100L))

        // Server confirms the optimistic message with same clientId -> same key -> no replay
        val confirmed = userMsg("srv-u-99", 20.0, clientId = "c1", optimistic = false)
        tracker.sync(history + confirmed, loadingInitial = false, nowMs = 2_400L)
        assertFalse(tracker.claimEntrance(ChatLogic.getChatMessageKey(confirmed), nowMs = 2_410L))
    }

    @Test
    fun `prepended older paginated history never animates`() {
        val tracker = ChatMessageEntranceTracker()
        val initial = listOf(userMsg("u50", 50.0), assistantMsg("a51", 51.0))
        tracker.sync(initial, loadingInitial = false, nowMs = 1_000L)

        val older = listOf(userMsg("u48", 48.0), assistantMsg("a49", 49.0))
        tracker.sync(older + initial, loadingInitial = false, nowMs = 2_000L)

        assertFalse(tracker.claimEntrance("u48", nowMs = 2_010L))
        assertFalse(tracker.claimEntrance("a49", nowMs = 2_010L))
    }

    @Test
    fun `first user message in empty chat animates after initial load settles`() {
        val tracker = ChatMessageEntranceTracker()
        tracker.sync(emptyList(), loadingInitial = false, nowMs = 1_000L)

        val firstMsg = userMsg("u1", 10.0, clientId = "c0", optimistic = true)
        val key = ChatLogic.getChatMessageKey(firstMsg)
        tracker.sync(listOf(firstMsg), loadingInitial = false, nowMs = 1_500L)

        assertTrue(tracker.claimEntrance(key, nowMs = 1_520L))
        assertFalse(tracker.claimEntrance(key, nowMs = 1_550L))
    }

    @Test
    fun `live user message arriving at tail animates while assistant messages and bulk catch-up do not`() {
        val tracker = ChatMessageEntranceTracker()
        val initial = listOf(userMsg("u1", 10.0))
        tracker.sync(initial, loadingInitial = false, nowMs = 1_000L)

        // Single user message arriving live from another device
        val remoteUser = userMsg("u2", 20.0)
        val remoteAssistant = assistantMsg("a2", 21.0)
        tracker.sync(initial + remoteUser + remoteAssistant, loadingInitial = false, nowMs = 2_000L)

        assertTrue(tracker.claimEntrance("u2", nowMs = 2_050L))
        assertFalse(tracker.claimEntrance("a2", nowMs = 2_050L))

        // Bulk reconnect catch-up (> 4 unseen items) does not trigger a storm of entrances
        val bulk = (3..9).map { idx -> userMsg("u$idx", 30.0 + idx) }
        tracker.sync(initial + remoteUser + remoteAssistant + bulk, loadingInitial = false, nowMs = 3_000L)
        for (m in bulk) {
            assertFalse("Bulk catch-up message ${m.id} should not animate", tracker.claimEntrance(m.id, nowMs = 3_010L))
        }
    }

    @Test
    fun `unclaimed entrance expires after entrance window`() {
        val tracker = ChatMessageEntranceTracker(entranceWindowMs = 2_000L)
        tracker.sync(listOf(userMsg("u1", 10.0)), loadingInitial = false, nowMs = 1_000L)

        val arriving = userMsg("u2", 20.0)
        tracker.sync(listOf(userMsg("u1", 10.0), arriving), loadingInitial = false, nowMs = 2_000L)

        // Claiming much later (e.g. user was scrolled up and scrolled down 5 seconds later) does not animate
        assertFalse(tracker.claimEntrance("u2", nowMs = 5_000L))
    }
}
