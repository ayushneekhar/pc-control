package com.neekhar.pccontrol.feature.chat

import com.neekhar.pccontrol.core.network.PcApiClient
import com.neekhar.pccontrol.feature.agent.AgentSettingsPatch
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatCaptainTest {
    @Test
    fun disableIsExplicitAndOtherSettingsAreOmitted() {
        val patch = AgentSettingsPatch(t3CaptainsEnabled = false)
        assertEquals("""{"t3_captains_enabled":false}""", PcApiClient.DefaultJson.encodeToString(patch))
    }

    @Test
    fun statusSurvivesIdleAndClearsOnDemotion() {
        val history = ChatMessagesResponse(t3CaptainsEnabled = true, userStatusUpdate = "Checking")
        var state = ChatReducer.onMessagesLoaded(ChatUiState(), history)
        assertEquals("Checking", state.captainStatus)
        fun update(event: String, enabled: Boolean, text: String) {
            val data = """{"running":false,"t3_captains_enabled":$enabled,"user_status_update":"$text"}"""
            val parsed = ChatLogic.parseChatSseBlocks("event: $event\ndata: $data\n\n")
            state = ChatReducer.onSseEvent(state, parsed.events.single())
        }
        update("snapshot", true, "Building")
        assertEquals("Building", state.captainStatus)
        update("state", true, "Ready")
        assertEquals("Ready", state.captainStatus)
        update("state", false, "Old status")
        assertNull(state.captainStatus)
    }
}
