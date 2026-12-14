package com.neekhar.pccontrol.feature.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class McpServersStateTest {
    private val data = McpServersResponse(
        servers = listOf(
            McpServerInfo(name = "apex", enabled = true, toolCount = 32),
            McpServerInfo(name = "playwright", enabled = true, toolCount = 20),
            McpServerInfo(name = "posthog", enabled = false, toolCount = 1),
            McpServerInfo(name = "cloudflare", enabled = false, toolCount = null, probing = true),
        ),
        enabledCount = 2,
        totalCount = 4,
        totalEnabledTools = 52,
    )

    @Test
    fun summaryCountsEnabledServersAndTools() {
        assertNull(McpServersUiState().summary)
        assertEquals("2 / 4 enabled · 52 tools", McpServersUiState(data = data).summary)
    }

    @Test
    fun summaryReflectsOptimisticToggles() {
        val state = McpServersUiState(data = data, pending = mapOf("posthog" to true, "apex" to false))
        assertEquals("2 / 4 enabled · 21 tools", state.summary)
        assertEquals(true, state.enabledOf(data.servers[2]))
    }

    @Test
    fun toolLabels() {
        assertEquals("32 tools", mcpToolLabel(data.servers[0]))
        assertEquals("1 tool", mcpToolLabel(data.servers[2]))
        assertEquals("Probing…", mcpToolLabel(data.servers[3]))
        assertEquals("—", mcpToolLabel(McpServerInfo(name = "x")))
    }
}
