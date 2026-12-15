package com.neekhar.pccontrol.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatMessageGroupingTest {

    private fun userMsg(id: String, text: String = "hi", status: String = ChatStatuses.DONE) =
        ChatMessage(id = id, role = ChatRoles.USER, text = text, status = status)

    private fun assistantMsg(id: String, text: String = "ok", status: String = ChatStatuses.DONE) =
        ChatMessage(id = id, role = ChatRoles.ASSISTANT, text = text, status = status)

    private fun systemMsg(id: String, text: String = "New chat") =
        ChatMessage(id = id, role = ChatRoles.SYSTEM, text = text, status = ChatStatuses.DONE)

    @Test
    fun consecutiveUserMessages_tightenSpacingAndMarkGroupPositions() {
        val messages = listOf(
            userMsg("u1", "first"),
            userMsg("u2", "second"),
            userMsg("u3", "third"),
        )
        val info = ChatMessageGrouping.computeGroupInfo(messages)
        assertEquals(3, info.size)

        // First in group
        assertFalse(info[0].groupedWithPrevious)
        assertTrue(info[0].groupedWithNext)
        assertEquals(0, info[0].topSpacingDp)

        // Middle in group
        assertTrue(info[1].groupedWithPrevious)
        assertTrue(info[1].groupedWithNext)
        assertEquals(ChatMessageGrouping.GROUPED_SPACING_DP, info[1].topSpacingDp)

        // Last in group
        assertTrue(info[2].groupedWithPrevious)
        assertFalse(info[2].groupedWithNext)
        assertEquals(ChatMessageGrouping.GROUPED_SPACING_DP, info[2].topSpacingDp)
    }

    @Test
    fun senderSwitch_usesDefaultComfortableSpacing() {
        val messages = listOf(
            userMsg("u1"),
            assistantMsg("a1"),
            userMsg("u2"),
        )
        val info = ChatMessageGrouping.computeGroupInfo(messages)

        assertEquals(0, info[0].topSpacingDp)
        assertFalse(info[0].groupedWithNext)

        assertEquals(ChatMessageGrouping.DEFAULT_SPACING_DP, info[1].topSpacingDp)
        assertFalse(info[1].groupedWithPrevious)
        assertFalse(info[1].groupedWithNext)

        assertEquals(ChatMessageGrouping.DEFAULT_SPACING_DP, info[2].topSpacingDp)
        assertFalse(info[2].groupedWithPrevious)
        assertFalse(info[2].groupedWithNext)
    }

    @Test
    fun systemBoundaryAndNewDivider_breakGroupingBetweenSameSender() {
        val withSystem = listOf(
            userMsg("u1"),
            systemMsg("s1"),
            userMsg("u2"),
        )
        val sysInfo = ChatMessageGrouping.computeGroupInfo(withSystem)
        assertFalse(sysInfo[0].groupedWithNext)
        assertEquals(ChatMessageGrouping.DEFAULT_SPACING_DP, sysInfo[1].topSpacingDp)
        assertFalse(sysInfo[2].groupedWithPrevious)
        assertEquals(ChatMessageGrouping.DEFAULT_SPACING_DP, sysInfo[2].topSpacingDp)

        val withNewDivider = listOf(
            userMsg("u1"),
            userMsg("u2"),
        )
        val divInfo = ChatMessageGrouping.computeGroupInfo(
            messages = withNewDivider,
            newDividerAfterMessageId = "u1",
        )
        assertFalse(divInfo[0].groupedWithNext)
        assertFalse(divInfo[1].groupedWithPrevious)
        assertEquals(ChatMessageGrouping.DEFAULT_SPACING_DP, divInfo[1].topSpacingDp)
    }

    @Test
    fun pendingAssistantCard_doesNotGroupWithCompletedAssistant() {
        val messages = listOf(
            assistantMsg("a1", "Earlier reply"),
            assistantMsg("a2", "", status = ChatStatuses.PENDING),
        )
        val info = ChatMessageGrouping.computeGroupInfo(messages)
        assertFalse(info[0].groupedWithNext)
        assertFalse(info[1].groupedWithPrevious)
        assertEquals(ChatMessageGrouping.DEFAULT_SPACING_DP, info[1].topSpacingDp)
    }

    @Test
    fun consecutiveCompletedAssistantMessages_groupTightly() {
        val messages = listOf(
            assistantMsg("a1", "Part 1"),
            assistantMsg("a2", "Part 2"),
        )
        val info = ChatMessageGrouping.computeGroupInfo(messages)
        assertTrue(info[0].groupedWithNext)
        assertTrue(info[1].groupedWithPrevious)
        assertEquals(ChatMessageGrouping.GROUPED_SPACING_DP, info[1].topSpacingDp)
    }

    @Test
    fun userBubbleCorners_tightenTouchingInnerRightCornersOnly() {
        // Standalone
        assertEquals(
            BubbleCornerRadii(topStartDp = 18, topEndDp = 18, bottomStartDp = 18, bottomEndDp = 5),
            ChatMessageGrouping.userBubbleCorners(groupedWithPrevious = false, groupedWithNext = false),
        )
        // First in group (touches below)
        assertEquals(
            BubbleCornerRadii(topStartDp = 18, topEndDp = 18, bottomStartDp = 18, bottomEndDp = 6),
            ChatMessageGrouping.userBubbleCorners(groupedWithPrevious = false, groupedWithNext = true),
        )
        // Middle in group (touches above and below)
        assertEquals(
            BubbleCornerRadii(topStartDp = 18, topEndDp = 6, bottomStartDp = 18, bottomEndDp = 6),
            ChatMessageGrouping.userBubbleCorners(groupedWithPrevious = true, groupedWithNext = true),
        )
        // Last in group (touches above)
        assertEquals(
            BubbleCornerRadii(topStartDp = 18, topEndDp = 6, bottomStartDp = 18, bottomEndDp = 5),
            ChatMessageGrouping.userBubbleCorners(groupedWithPrevious = true, groupedWithNext = false),
        )
    }
}
