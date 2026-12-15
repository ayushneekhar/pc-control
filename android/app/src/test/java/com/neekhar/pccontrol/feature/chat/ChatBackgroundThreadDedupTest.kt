package com.neekhar.pccontrol.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatBackgroundThreadDedupTest {

    private val runningLink = "https://app.t3.codes/threads/env-1/mcp%3Arun-1"
    private val otherLink = "t3-thread://v2/env-1/thr-other"

    @Test
    fun activeBackgroundThreadIds_collectsThreadIdAndLinkIds() {
        val ids = ChatLogic.activeBackgroundThreadIds(
            listOf(
                ChatBackgroundTask(taskId = "t1", threadId = "mcp:run-1"),
                ChatBackgroundTask(taskId = "t2", threadId = null, link = "t3-thread://v2/env-1/thr-2"),
                ChatBackgroundTask(taskId = "t3", threadId = "  "),
            ),
        )
        assertEquals(setOf("mcp:run-1", "thr-2"), ids)
        assertTrue(ChatLogic.activeBackgroundThreadIds(emptyList()).isEmpty())
    }

    @Test
    fun t3Links_hidesPreviewForActiveBackgroundThreadOnly() {
        val links = listOf("PC Control: fix" to runningLink, "Other" to otherLink)
        val active = ChatLogic.activeBackgroundThreadIds(
            listOf(ChatBackgroundTask(threadId = "mcp:run-1", status = "running")),
        )
        assertEquals(
            listOf("Other" to otherLink),
            ChatLogic.t3LinksWithoutActiveBackground(links, active),
        )
    }

    @Test
    fun t3Links_showNormallyOnceBackgroundTaskFinishes() {
        val links = listOf("PC Control: fix" to runningLink)
        assertEquals(links, ChatLogic.t3LinksWithoutActiveBackground(links, emptySet()))
    }

    @Test
    fun t3Links_matchActiveTaskByLinkWhenThreadIdMissing() {
        val links = listOf("PC Control: fix" to runningLink)
        val active = ChatLogic.activeBackgroundThreadIds(
            listOf(ChatBackgroundTask(link = "t3-thread://v2/env-1/mcp:run-1")),
        )
        assertTrue(ChatLogic.t3LinksWithoutActiveBackground(links, active).isEmpty())
    }

    @Test
    fun t3Links_fromMessageText_dedupAgainstBackgroundTasks() {
        val text = "Launched a delegate: [PC Control: polish]($runningLink)"
        val parsed = ChatLogic.extractT3ThreadLinks(text)
        assertEquals(1, parsed.size)
        val active = setOf("mcp:run-1")
        assertTrue(ChatLogic.t3LinksWithoutActiveBackground(parsed, active).isEmpty())
    }
}
