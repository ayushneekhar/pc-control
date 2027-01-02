package com.neekhar.pccontrol.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatBackgroundThreadsTest {
    private val running = ChatBackgroundThread("a", "Build", "running", "captain", canStop = true)
    private val question = ChatBackgroundThread("b", "Check", "needs_input", "delegate", needsInputId = "question:b:q")
    private val recent = ChatBackgroundThread("c", "Watch", "completed", "watch", settledAt = 2000.0)

    @Test
    fun pillCountsOnlyActiveAndWarnsWhenAnyNeedInput() {
        assertNull(ChatLogic.backgroundThreadsPill(emptyList(), 0.0, 2001.0))
        assertEquals(BackgroundThreadsPillState(1, false),
            ChatLogic.backgroundThreadsPill(listOf(running, recent), 0.0, 2001.0))
        assertEquals(BackgroundThreadsPillState(2, true),
            ChatLogic.backgroundThreadsPill(listOf(running, recent, question), 0.0, 2001.0))
        assertEquals(BackgroundThreadsPillState(1, true),
            ChatLogic.backgroundThreadsPill(listOf(question), 0.0, 2001.0))
    }

    @Test
    fun unseenRecentExpiresAtThirtyMinutes() {
        val rows = listOf(recent, recent.copy(state = "stopped", settledAt = 1900.0))
        assertEquals(BackgroundThreadsPillState(0, false), ChatLogic.backgroundThreadsPill(rows, 1999.0, 3799.0))
        assertNull(ChatLogic.backgroundThreadsPill(rows, 2000.0, 2001.0))
        assertNull(ChatLogic.backgroundThreadsPill(rows, 0.0, 3800.0))
    }

    @Test
    fun snapshotAndReplayKeepTheHighestRevisionEvenWhenMainChatIsIdle() {
        val row = """{"thread_id":"a","title":"Build","source":"captain","state":"running","can_stop":true}"""
        val events = ChatLogic.parseChatSseBlocks(
            "event: snapshot\ndata: " +
                """{"engine":"gemini","running":false,"threads":[$row],"threads_rev":5,"server_id":"boot","ts":20}""" +
                "\n\nid: 9\nevent: threads\ndata: " +
                """{"threads":[],"threads_rev":4,"ts":19}""" + "\n\n",
        ).events
        val initial = ChatReducer.onSseEvent(ChatUiState(), events.first())
        assertFalse(initial.running)
        assertEquals(listOf(running), initial.threads)
        val replayed = ChatReducer.onSseEvent(initial, events.last())
        assertEquals(5L, replayed.threadsRev)
        assertEquals(9L, replayed.lastSseEventId)
        assertEquals(initial.threads, replayed.threads)
        val equal = ChatReducer.onSseEvent(replayed, ChatSseEvent.Threads(emptyList(), 5))
        assertEquals(initial.threads, equal.threads)
        val newer = ChatReducer.onSseEvent(equal, ChatSseEvent.Threads(listOf(question), 6, 21, 10))
        assertEquals(listOf(question), newer.threads)
        assertEquals(21L, newer.threadsUpdatedAt)
        val cleared = ChatReducer.onSseEvent(newer, ChatSseEvent.Threads(emptyList(), 7))
        assertTrue(cleared.threads.isEmpty())
    }

    @Test
    fun messagesCannotOverwriteNewerThreadsAndRestartAllowsLowerRevision() {
        val initial = ChatReducer.onMessagesLoaded(
            ChatUiState(), ChatMessagesResponse(threads = listOf(recent), threadsRev = 3, serverId = "one"),
        )
        assertEquals(listOf(recent), initial.threads)
        val stale = ChatReducer.onMessagesLoaded(initial, ChatMessagesResponse(threadsRev = 2, serverId = "one"))
        assertEquals(initial.threads, stale.threads)
        val restarted = ChatReducer.onSseEvent(
            stale, ChatSseEvent.Snapshot("gemini", false, null, emptyList(), 25, serverId = "two"),
        )
        assertTrue(restarted.threads.isEmpty())
        assertEquals(0L, restarted.threadsRev)
    }

    @Test
    fun focusedQuestionCanBeReopenedAheadOfAnotherThreadsSecret() {
        val secret = PendingUserRequest("q", "a", kind = PendingRequestKind.SECRET)
        val ask = PendingUserRequest("q", "b")
        val state = ChatUiState(pendingRequests = listOf(secret, ask), dismissedRequestIds = setOf(ask.key))
        val focused = ChatReducer.reopenPendingRequest(state, ask.key).copy(focusedRequestKey = ask.key)
        assertEquals(ask, focused.visiblePendingQuestion)
        assertEquals(secret, ChatReducer.onPendingInputs(focused, listOf(secret), emptyList()).visibleSecretRequest)
    }
}
