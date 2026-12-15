package com.neekhar.pccontrol.feature.chat

import androidx.compose.runtime.Immutable

/**
 * Grouping and spacing metadata for a single message inside the chat list.
 */
@Immutable
data class ChatMessageGroupInfo(
    val groupedWithPrevious: Boolean = false,
    val groupedWithNext: Boolean = false,
    val topSpacingDp: Int = 0,
) {
    val isFirstInGroup: Boolean get() = !groupedWithPrevious
    val isLastInGroup: Boolean get() = !groupedWithNext
}

/**
 * Corner radii (in dp) for a right-aligned user chat bubble.
 */
@Immutable
data class BubbleCornerRadii(
    val topStartDp: Int,
    val topEndDp: Int,
    val bottomStartDp: Int,
    val bottomEndDp: Int,
)

/**
 * Pure WhatsApp / Telegram-style consecutive message grouping rules.
 *
 * - Consecutive messages from the same sender (without a system row, pending activity card,
 *   or unread "New" divider between them) tighten vertical spacing to [GROUPED_SPACING_DP].
 * - Sender switches, system boundaries, pending activity cards, and dividers keep
 *   [DEFAULT_SPACING_DP].
 * - Grouped user bubbles tighten their touching right-side inner corner(s) to
 *   [GROUPED_INNER_CORNER_DP] while keeping outer corners at [OUTER_CORNER_DP].
 */
object ChatMessageGrouping {
    const val GROUPED_SPACING_DP = 3
    const val DEFAULT_SPACING_DP = 14

    const val OUTER_CORNER_DP = 18
    const val GROUPED_INNER_CORNER_DP = 6
    const val TAIL_CORNER_DP = 5

    fun canGroup(
        previous: ChatMessage,
        current: ChatMessage,
        newDividerAfterMessageId: String? = null,
    ): Boolean {
        if (previous.isSystem || current.isSystem) return false
        if (previous.isPending || current.isPending) return false
        if (newDividerAfterMessageId != null && previous.id == newDividerAfterMessageId) return false
        return previous.role == current.role
    }

    fun groupInfoAt(
        messages: List<ChatMessage>,
        index: Int,
        newDividerAfterMessageId: String? = null,
    ): ChatMessageGroupInfo {
        if (index !in messages.indices) return ChatMessageGroupInfo()
        val current = messages[index]
        val prev = messages.getOrNull(index - 1)
        val next = messages.getOrNull(index + 1)

        val groupedWithPrev = prev != null && canGroup(prev, current, newDividerAfterMessageId)
        val groupedWithNext = next != null && canGroup(current, next, newDividerAfterMessageId)
        val topSpacingDp = when {
            index == 0 -> 0
            groupedWithPrev -> GROUPED_SPACING_DP
            else -> DEFAULT_SPACING_DP
        }
        return ChatMessageGroupInfo(
            groupedWithPrevious = groupedWithPrev,
            groupedWithNext = groupedWithNext,
            topSpacingDp = topSpacingDp,
        )
    }

    fun computeGroupInfo(
        messages: List<ChatMessage>,
        newDividerAfterMessageId: String? = null,
    ): List<ChatMessageGroupInfo> =
        List(messages.size) { index -> groupInfoAt(messages, index, newDividerAfterMessageId) }

    fun userBubbleCorners(
        groupedWithPrevious: Boolean,
        groupedWithNext: Boolean,
    ): BubbleCornerRadii = BubbleCornerRadii(
        topStartDp = OUTER_CORNER_DP,
        topEndDp = if (groupedWithPrevious) GROUPED_INNER_CORNER_DP else OUTER_CORNER_DP,
        bottomStartDp = OUTER_CORNER_DP,
        bottomEndDp = if (groupedWithNext) GROUPED_INNER_CORNER_DP else TAIL_CORNER_DP,
    )
}
