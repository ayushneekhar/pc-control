package com.neekhar.pccontrol.feature.chat

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatHistoryJumpTest {

    private val history = (0 until 2500).map {
        ChatMessage(id = "m$it", role = ChatRoles.USER, text = "message $it", createdAt = it.toDouble())
    }

    private class Loader(var state: ChatUiState, val server: (String) -> ChatMessagesResponse) {
        var fetches = 0

        fun load(targetId: String): Boolean = runBlocking {
            loadHistoryUntilMessage(
                targetId = targetId,
                current = { state },
                fetch = { before ->
                    fetches += 1
                    server(before)
                },
                onLoaded = { state = ChatReducer.onOlderMessagesLoaded(state, it.messages, it.hasMore) },
            )
        }
    }

    private fun latest() = ChatUiState(messages = history.takeLast(50), hasMore = true)

    private fun page(from: Int, before: String) = ChatMessagesResponse(
        messages = history.subList(from, history.indexOfFirst { it.id == before }),
        hasMore = from > 0,
    )

    @Test
    fun jumpsDirectlyToOldestMatchInOneFetch() {
        val loader = Loader(latest()) { before -> page(from = 2, before = before) }
        assertTrue(loader.load("m12"))
        assertEquals(1, loader.fetches)
        // m2 is first, plus the "Load earlier" row.
        assertEquals(11, lazyIndexOfMessage(loader.state.listItems, "m12", loader.state.hasMore))
        assertEquals(history.drop(2), loader.state.messages)
    }

    @Test
    fun keepsPagingPastSixPagesWhenServerIgnoresIncludeId() {
        val loader = Loader(latest()) { before ->
            page(from = maxOf(0, history.indexOfFirst { it.id == before } - 200), before = before)
        }
        assertTrue(loader.load("m12"))
        assertEquals(13, loader.fetches)
    }

    @Test
    fun stopsWhenTargetIsGoneOrNothingNewArrives() {
        val gone = Loader(latest()) { before -> page(from = 0, before = before) }
        assertFalse(gone.load("missing"))
        assertEquals(1, gone.fetches)

        val stuck = Loader(latest()) { ChatMessagesResponse(messages = history.takeLast(5), hasMore = true) }
        assertFalse(stuck.load("missing"))
        assertEquals(1, stuck.fetches)
    }

    @Test
    fun prependKeepsOrderWhenPageFillsGapInsideLoadedRange() {
        val current = listOf(history[5], history[20])
        val merged = ChatLogic.prependOlderMessages(history.subList(2, 21), current)
        assertEquals(history.subList(2, 21), merged)
    }

    @Test
    fun lazyIndexAccountsForLoadEarlierRow() {
        val items = history.take(3)
        assertEquals(2, lazyIndexOfMessage(items, "m2", hasMore = false))
        assertEquals(3, lazyIndexOfMessage(items, "m2", hasMore = true))
        assertEquals(-1, lazyIndexOfMessage(items, "nope", hasMore = true))
    }
}
