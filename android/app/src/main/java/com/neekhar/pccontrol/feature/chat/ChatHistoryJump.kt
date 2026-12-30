package com.neekhar.pccontrol.feature.chat

/**
 * Loads older history until [targetId] is in the list, so jumping straight to the oldest search
 * match works no matter how far back it is.
 *
 * One [fetch] is normally enough: the server widens the page to reach `include_id`. The loop only
 * covers servers that return a plain page instead, and ends when a fetch adds nothing new.
 */
internal suspend fun loadHistoryUntilMessage(
    targetId: String,
    current: () -> ChatUiState,
    fetch: suspend (beforeId: String) -> ChatMessagesResponse,
    onLoaded: (ChatMessagesResponse) -> Unit,
): Boolean {
    while (true) {
        val state = current()
        if (state.listItems.any { it.id == targetId }) return true
        val oldest = state.messages.firstOrNull { !it.optimistic } ?: return false
        val loadedIds = state.messages.mapTo(HashSet(state.messages.size)) { it.id }
        val res = fetch(oldest.id)
        onLoaded(res)
        if (res.messages.none { it.id !in loadedIds && it.id !in current().deletedIds }) return false
        if (!res.hasMore) return current().listItems.any { it.id == targetId }
    }
}

/** LazyColumn index of [messageId] in [listItems], or -1. "Load earlier" takes the first slot. */
internal fun lazyIndexOfMessage(
    listItems: List<ChatMessage>,
    messageId: String,
    hasMore: Boolean,
): Int {
    val idx = listItems.indexOfFirst { it.id == messageId }
    return if (idx < 0) -1 else idx + if (hasMore) 1 else 0
}
