package com.neekhar.pccontrol.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelSelectionTest {
    private val settings = ChatAgentSettings(
        claude = ClaudeAgentConfig(model = "sonnet", effort = "medium"),
        gemini = GeminiAgentConfig(instanceId = "work", model = "flash", thoughtLevel = "low"),
        kiro = KiroAgentConfig(
            model = "default",
            models = listOf(
                AgentModelOption("default", "Auto", efforts = emptyList()),
                AgentModelOption("opus", "Opus", efforts = listOf("high", "max")),
            ),
        ),
        codex = CodexAgentConfig(model = "astra", reasoningEffort = "high"),
    )

    @Test
    fun unchangedProviderDefaultsRequireNoSettingsWrite() {
        for (engine in listOf(ChatEngines.CLAUDE, ChatEngines.GEMINI, ChatEngines.KIRO, ChatEngines.CODEX)) {
            val result = settings.provider(engine).saved.result(settings)
            assertEquals(engine, result.engine)
            assertTrue(result.patch.isEmpty)
        }
    }

    @Test
    fun claudeAndGeminiOnlyPatchTheChosenProvider() {
        val claude = settings.provider(ChatEngines.CLAUDE).saved.copy(model = "opus", effort = "high")
        assertEquals(
            ChatAgentSettingsPatch(claude = ClaudeSettingsPatch(model = "opus", effort = "high")),
            claude.result(settings).patch,
        )
        val gemini = settings.provider(ChatEngines.GEMINI).saved.copy(instance = "personal", effort = "medium")
        assertEquals(
            ChatAgentSettingsPatch(gemini = GeminiSettingsPatch(instanceId = "personal", thoughtLevel = "medium")),
            gemini.result(settings).patch,
        )
    }

    @Test
    fun kiroRespectsPerModelEffortsAndIncludesModeInOnePatch() {
        val provider = settings.provider(ChatEngines.KIRO)
        val opus = provider.selectModel(provider.saved, "opus")
        assertEquals("high", opus.effort)
        assertEquals(
            KiroSettingsPatch(model = "opus", reasoningEffort = "max", mode = "spec"),
            opus.copy(effort = "max", mode = "spec").result(settings).patch.kiro,
        )
        assertTrue(provider.selectModel(opus, "default").result(settings).patch.isEmpty)
    }

    @Test
    fun codexRetryAfterSuccessfulWriteOnlyNeedsEngineSwitch() {
        val draft = settings.provider(ChatEngines.CODEX).saved.copy(instance = "work", effort = "medium", fast = true)
        assertEquals(
            CodexSettingsPatch(instanceId = "work", reasoningEffort = "medium", fastMode = true, serviceTier = "priority"),
            draft.result(settings).patch.codex,
        )
        val confirmed = settings.copy(
            codex = settings.codex.copy(instanceId = "work", reasoningEffort = "medium", serviceTier = "priority"),
        )
        assertTrue(draft.result(confirmed).patch.isEmpty)
    }
}
