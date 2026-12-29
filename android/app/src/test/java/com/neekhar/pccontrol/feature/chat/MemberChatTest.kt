package com.neekhar.pccontrol.feature.chat

import com.neekhar.pccontrol.core.storage.ChatBusySendMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MemberChatTest {

    @Test
    fun placeholderNeverNamesAModel() {
        assertEquals("Message…", QuestionComposerLogic.placeholder(null, null, false, ChatBusySendMode.STEER))
        assertEquals("Message…", QuestionComposerLogic.placeholder(null, null, false, ChatBusySendMode.QUEUE))
        assertEquals("Steer…", QuestionComposerLogic.placeholder(null, null, true, ChatBusySendMode.STEER))
        assertEquals("Queue a follow-up…", QuestionComposerLogic.placeholder(null, null, true, ChatBusySendMode.QUEUE))
        // The admin composer still names the engine.
        assertEquals("Message Gemini", QuestionComposerLogic.placeholder(null, "Gemini", false, ChatBusySendMode.STEER))
    }

    @Test
    fun assistantEngineIsNeutral() {
        assertEquals(ChatEngines.ASSISTANT, ChatEngines.normalize("assistant"))
        assertEquals("Assistant", ChatLogic.formatEngineLabel(ChatEngines.ASSISTANT))
        assertEquals(ChatEngines.CLAUDE, ChatEngines.normalize("something-else"))
    }

    @Test
    fun slashMenuHidesModelAndUsageCommands() {
        assertEquals(
            setOf("/new", "/plan", "/search", "/stop", "/stash"),
            SlashCommands.match("/", running = true, isMember = true).map { it.command }.toSet(),
        )
        assertTrue(SlashCommands.match("/gemini", running = false, isMember = true).isEmpty())
        assertTrue(SlashCommands.match("/quo", running = false, isMember = true).isEmpty())
    }
}
