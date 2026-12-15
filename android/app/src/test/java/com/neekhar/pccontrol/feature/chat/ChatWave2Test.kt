package com.neekhar.pccontrol.feature.chat

import com.neekhar.pccontrol.feature.agent.AgentUsageAccount
import com.neekhar.pccontrol.feature.agent.AgentUsageResponse
import com.neekhar.pccontrol.feature.agent.AgentUsageWindow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class ChatWave2Test {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun pendingRequestParser_parsesStringAndObjectOptionsAndMultiSelect() {
        val raw = json.parseToJsonElement(
            """
            {
              "requestId": "req-42",
              "questions": [
                {
                  "id": "deploy",
                  "header": "Release",
                  "question": "Deploy to production?",
                  "options": ["Yes", "No"]
                },
                {
                  "question": "Pick targets",
                  "is_multi_select": true,
                  "options": [
                    {"label": "Android", "value": "android", "description": "Build release APK"},
                    {"label": "Server", "value": "server"}
                  ]
                }
              ]
            }
            """.trimIndent(),
        ).jsonObject

        val parsed = PendingRequestParser.parse(raw, fallbackThreadId = "thr-1")
        assertNotNull(parsed)
        assertEquals("req-42", parsed!!.requestId)
        assertEquals("thr-1", parsed.threadId)
        assertEquals(PendingRequestKind.QUESTION, parsed.kind)
        assertEquals(2, parsed.questions.size)

        val q0 = parsed.questions[0]
        assertEquals("deploy", q0.key)
        assertFalse(q0.multiSelect)
        assertEquals(listOf("Yes", "No"), q0.options.map { it.label })

        val q1 = parsed.questions[1]
        assertEquals("1", q1.key)
        assertTrue(q1.multiSelect)
        assertEquals("Build release APK", q1.options[0].description)
        assertEquals("android", q1.options[0].value)
    }

    @Test
    fun pendingRequestParser_parsesExplicitSecretRequestAndFields() {
        val raw = json.parseToJsonElement(
            """
            {
              "requestId": "sec-9",
              "kind": "secret",
              "label": "Cloudflare API Token",
              "reason": "Needed to verify tunnel status",
              "fields": [
                {"name": "email", "label": "Account email", "secret": false},
                {"name": "token", "label": "API token", "secret": true}
              ]
            }
            """.trimIndent(),
        ).jsonObject

        val parsed = PendingRequestParser.parse(raw)
        assertNotNull(parsed)
        assertEquals(PendingRequestKind.SECRET, parsed!!.kind)
        assertEquals("Cloudflare API Token", parsed.title)
        assertEquals(2, parsed.secretFields.size)
        assertFalse(parsed.secretFields[0].isSecret)
        assertTrue(parsed.secretFields[1].isSecret)
    }

    @Test
    fun secretPromptDetector_detectsCredentialPromptAndRespectsDismissal() {
        val askMsg = ChatMessage(
            id = "m-ask",
            role = ChatRoles.ASSISTANT,
            text = "Please enter your sudo password so I can restart the service.",
            status = ChatStatuses.DONE,
        )
        val detected = SecretPromptDetector.detectFromLatestAssistant(
            messages = listOf(askMsg),
            running = false,
            dismissedIds = emptySet(),
            hasActiveServerSecretRequest = false,
        )
        assertNotNull(detected)
        assertEquals(PendingRequestKind.SECRET, detected!!.kind)
        assertEquals("Sudo password", detected.title)

        // Dismissed ID suppresses detection
        val suppressed = SecretPromptDetector.detectFromLatestAssistant(
            messages = listOf(askMsg),
            running = false,
            dismissedIds = setOf(detected.requestId),
            hasActiveServerSecretRequest = false,
        )
        assertNull(suppressed)

        // Normal message does not trigger false positives
        val normal = ChatMessage(
            id = "m-ok",
            role = ChatRoles.ASSISTANT,
            text = "All tests passed and the APK build succeeded.",
            status = ChatStatuses.DONE,
        )
        assertNull(
            SecretPromptDetector.detectFromLatestAssistant(
                messages = listOf(normal),
                running = false,
                dismissedIds = emptySet(),
                hasActiveServerSecretRequest = false,
            ),
        )
    }

    @Test
    fun proposedPlanParser_detectsMarkdownHeadingAndXmlPlanBlocks() {
        val md = """
            Here is what I suggest:

            ## Proposed Plan
            We will update the composer in two clean steps.
            1. **Add models**: Define Kotlin serialization models for pending requests.
            2. **Wire UI**: Render interactive option pills above the composer.
        """.trimIndent()

        val parsed = ProposedPlanParser.detect(md)
        assertNotNull(parsed)
        assertEquals("Proposed Plan", parsed!!.title)
        assertEquals("Here is what I suggest:", parsed.beforePlanText)
        assertEquals(2, parsed.steps.size)
        assertEquals("Add models", parsed.steps[0].title)
        assertEquals("Define Kotlin serialization models for pending requests.", parsed.steps[0].detail)
        assertEquals("Wire UI", parsed.steps[1].title)

        val xml = "<proposed_plan>\n1. Inspect schema\n2. Ship APK\n</proposed_plan>\nLet me know!"
        val parsedXml = ProposedPlanParser.detect(xml)
        assertNotNull(parsedXml)
        assertEquals(2, parsedXml!!.steps.size)
        assertEquals("Let me know!", parsedXml.afterPlanText)
    }

    @Test
    fun queuedRunParser_extractsQueuedRunIdAndText() {
        val raw: JsonObject = json.parseToJsonElement(
            """{"queuedRunId":"q-77","text":"Run unit tests next","attachmentCount":2}""",
        ).jsonObject
        val item = QueuedRunParser.parse(raw)
        assertNotNull(item)
        assertEquals("q-77", item!!.id)
        assertEquals("Run unit tests next", item.text)
        assertEquals(2, item.attachmentCount)
        assertEquals(QueuedRunSource.T3_QUEUE, item.source)
    }

    @Test
    fun slashCommands_filtersByPrefixAliasAndRunningState() {
        val allIdle = SlashCommands.match("/", running = false)
        assertTrue(allIdle.any { it.command == "/new" })
        assertTrue(allIdle.any { it.command == "/claude" })
        assertTrue(allIdle.any { it.command == "/gemini" })
        assertTrue(allIdle.any { it.command == "/kiro" })
        assertFalse(allIdle.any { it.command == "/stop" })

        val allRunning = SlashCommands.match("/", running = true)
        assertTrue(allRunning.any { it.command == "/stop" })

        val quotaMatch = SlashCommands.match("/quo", running = false)
        assertEquals(listOf("/usage"), quotaMatch.map { it.command })

        // Space hides menu once command arguments begin
        assertTrue(SlashCommands.match("/schedule every 5m", running = false).isEmpty())
    }

    @Test
    fun quotaStatusResolver_flagsNearLimitAndSuggestsHealthierInstance() {
        val settings = ChatAgentSettings(
            gemini = GeminiAgentConfig(
                instanceId = "ag-1",
                instances = listOf(
                    GeminiInstanceOption(id = "ag-1", label = "Antigravity 1", signedIn = true),
                    GeminiInstanceOption(id = "ag-2", label = "Antigravity 2", signedIn = true),
                ),
            ),
        )
        val usage = AgentUsageResponse(
            accounts = listOf(
                AgentUsageAccount(
                    id = "ag-1",
                    harness = "gemini",
                    label = "Antigravity 1",
                    signedIn = true,
                    fiveHour = AgentUsageWindow(remainingPct = 6.0, usedPct = 94.0),
                    weekly = AgentUsageWindow(remainingPct = 40.0, usedPct = 60.0),
                ),
                AgentUsageAccount(
                    id = "ag-2",
                    harness = "gemini",
                    label = "Antigravity 2",
                    signedIn = true,
                    fiveHour = AgentUsageWindow(remainingPct = 82.0, usedPct = 18.0),
                ),
            ),
        )

        val status = QuotaStatusResolver.resolve(
            engine = ChatEngines.GEMINI,
            settings = settings,
            usage = usage,
            now = Instant.ofEpochSecond(1_700_000_000L),
        )
        assertNotNull(status)
        assertEquals(94, status!!.usedPct)
        assertEquals(6, status.remainingPct)
        assertEquals("5h", status.windowShortLabel)
        assertTrue(status.isNearLimit)
        assertFalse(status.isAtLimit)
        assertNotNull(status.suggestedSwitch)
        assertEquals("ag-2", status.suggestedSwitch!!.targetInstanceId)
        assertEquals("Antigravity 2", status.suggestedSwitch!!.targetLabel)
    }

    @Test
    fun chatUiState_redactsSubmittedSecretClientIdFromListItems() {
        val secretMsg = ChatMessage(
            id = "srv-u-1",
            role = ChatRoles.USER,
            text = "super-secret-token-123",
            clientId = "cid-secret-1",
            status = ChatStatuses.DONE,
        )
        val state = ChatUiState(
            messages = listOf(secretMsg),
            redactedSecretClientIds = setOf("cid-secret-1"),
            loadingInitial = false,
        )
        val rendered = state.listItems.first()
        assertFalse(rendered.text.contains("super-secret-token-123"))
        assertTrue(rendered.text.contains("submitted securely"))
    }

    @Test
    fun chatUiState_deduplicatesQueuedMessagesBetweenTimelineAndQueuedRunsBar() {
        val earlierUser = ChatMessage(
            id = "u-earlier",
            role = ChatRoles.USER,
            text = "Check logs",
            createdAt = 10.0,
            queued = false,
        )
        val queuedLocal = ChatMessage(
            id = "u-queued-1",
            role = ChatRoles.USER,
            text = "Check logs",
            createdAt = 20.0,
            queued = true,
        )
        val queuedOptimistic = ChatMessage(
            id = "opt-queued-2",
            role = ChatRoles.USER,
            text = "Also restart service",
            createdAt = 21.0,
            queued = true,
            optimistic = true,
        )
        val state = ChatUiState(
            messages = listOf(earlierUser, queuedLocal, queuedOptimistic),
            queuedIds = setOf("u-queued-1", "opt-queued-2"),
            running = true,
            loadingInitial = false,
        )

        // Queued follow-ups appear in QueuedRunsBar (displayQueuedRuns) only, never duplicated in timeline
        assertEquals(listOf("u-queued-1", "opt-queued-2"), state.displayQueuedRuns.map { it.id })
        // Earlier non-queued message with identical text remains visible in timeline
        assertEquals(listOf("u-earlier", THINKING_INDICATOR_ID), state.listItems.map { it.id })
    }

    @Test
    fun kiroEngineQuotaResolverAndChipLabelWorkCleanly() {
        assertEquals(ChatEngines.KIRO, ChatEngines.normalize("kiro"))
        assertEquals("Kiro", ChatLogic.formatEngineLabel(ChatEngines.KIRO))

        val settings = ChatAgentSettings(
            kiro = KiroAgentConfig(
                instanceId = "kiro",
                model = "claude-opus-5.5",
                reasoningEffort = "high",
                mode = "spec",
                instances = listOf(
                    KiroInstanceOption(id = "kiro", label = "Kiro 1", signedIn = true),
                    KiroInstanceOption(id = "kiro-2", label = "Kiro 2", signedIn = true),
                ),
                models = listOf(
                    AgentModelOption(id = "default", label = "Auto", efforts = emptyList()),
                    AgentModelOption(
                        id = "claude-opus-5.5",
                        label = "Claude Opus 5.5",
                        efforts = listOf("low", "medium", "high", "xhigh", "max"),
                    ),
                ),
            ),
        )
        val usage = AgentUsageResponse(
            accounts = listOf(
                AgentUsageAccount(
                    id = "kiro",
                    harness = "kiro",
                    label = "Kiro 1",
                    signedIn = true,
                    monthly = AgentUsageWindow(remainingPct = 5.0, usedPct = 95.0),
                ),
                AgentUsageAccount(
                    id = "kiro-2",
                    harness = "kiro",
                    label = "Kiro 2",
                    signedIn = true,
                    monthly = AgentUsageWindow(remainingPct = 88.0, usedPct = 12.0),
                ),
            ),
        )

        val status = QuotaStatusResolver.resolve(
            engine = ChatEngines.KIRO,
            settings = settings,
            usage = usage,
            now = Instant.ofEpochSecond(1_700_000_000L),
        )
        assertNotNull(status)
        assertEquals(95, status!!.usedPct)
        assertEquals(5, status.remainingPct)
        assertEquals("mo", status.windowShortLabel)
        assertTrue(status.isNearLimit)
        assertEquals(ChatEngines.KIRO, status.suggestedSwitch?.targetEngine)
        assertEquals("kiro-2", status.suggestedSwitch?.targetInstanceId)
        assertEquals("Kiro 2", status.suggestedSwitch?.targetLabel)

        val uiState = ChatUiState(engine = ChatEngines.KIRO, agentSettings = settings)
        assertEquals("Opus 5.5 · High · Spec", uiState.modelChipLabel)
    }

    @Test
    fun codexEngineQuotaResolverSlashCommandAndChipLabelWorkCleanly() {
        assertEquals(ChatEngines.CODEX, ChatEngines.normalize("codex"))
        assertEquals("Codex", ChatLogic.formatEngineLabel(ChatEngines.CODEX))
        assertTrue(SlashCommands.match("/codex", running = false).any { it.action == SlashCommandAction.SWITCH_CODEX })
        assertTrue(SlashCommands.match("/openai", running = false).any { it.action == SlashCommandAction.SWITCH_CODEX })

        val settings = ChatAgentSettings(
            codex = CodexAgentConfig(
                instanceId = "codex",
                model = "gpt-6.3-astra",
                reasoningEffort = "persistent",
                fastMode = true,
                serviceTier = "priority",
                instances = listOf(
                    CodexInstanceOption(id = "codex", label = "Codex", signedIn = true),
                    CodexInstanceOption(id = "codex-2", label = "Codex 2", signedIn = true),
                ),
                models = listOf(
                    AgentModelOption(
                        id = "gpt-6.3-astra",
                        label = "GPT-6.3-Astra",
                        efforts = listOf("low", "medium", "high", "xhigh", "max", "ultra", "persistent"),
                        supportsFastMode = true,
                    ),
                ),
            ),
        )
        val usage = AgentUsageResponse(
            accounts = listOf(
                AgentUsageAccount(
                    id = "codex",
                    harness = "codex",
                    label = "Codex",
                    signedIn = true,
                    fiveHour = AgentUsageWindow(remainingPct = 4.0, usedPct = 96.0),
                    weekly = AgentUsageWindow(remainingPct = 55.0, usedPct = 45.0),
                ),
                AgentUsageAccount(
                    id = "codex-2",
                    harness = "codex",
                    label = "Codex 2",
                    signedIn = true,
                    fiveHour = AgentUsageWindow(remainingPct = 92.0, usedPct = 8.0),
                ),
            ),
        )

        val status = QuotaStatusResolver.resolve(
            engine = ChatEngines.CODEX,
            settings = settings,
            usage = usage,
            now = Instant.ofEpochSecond(1_700_000_000L),
        )
        assertNotNull(status)
        assertEquals(96, status!!.usedPct)
        assertEquals(4, status.remainingPct)
        assertEquals("5h", status.windowShortLabel)
        assertTrue(status.isNearLimit)
        assertEquals(ChatEngines.CODEX, status.suggestedSwitch?.targetEngine)
        assertEquals("codex-2", status.suggestedSwitch?.targetInstanceId)
        assertEquals("Codex 2", status.suggestedSwitch?.targetLabel)

        val uiState = ChatUiState(engine = ChatEngines.CODEX, agentSettings = settings)
        assertEquals("GPT-6.3-Astra · Persist · Fast", uiState.modelChipLabel)
    }

    @Test
    fun composerQuotaPillLabelAndWeeklyWindowAreShortAndUnambiguous() {
        val weeklyUsage = AgentUsageResponse(
            accounts = listOf(
                AgentUsageAccount(
                    id = "claude",
                    harness = "claude",
                    label = "Claude",
                    signedIn = true,
                    fiveHour = AgentUsageWindow(remainingPct = 98.0, usedPct = 2.0),
                    weekly = AgentUsageWindow(remainingPct = 70.0, usedPct = 30.0, refreshesIn = "3d 4h"),
                ),
            ),
        )
        val weeklyStatus = QuotaStatusResolver.resolve(
            engine = ChatEngines.CLAUDE,
            settings = null,
            usage = weeklyUsage,
            now = Instant.ofEpochSecond(1_700_000_000L),
        )
        assertNotNull(weeklyStatus)
        assertEquals("wk", weeklyStatus!!.windowShortLabel)
        assertEquals("70% wk", formatQuotaPillLabel(weeklyStatus))

        val fiveHourStatus = ActiveQuotaStatus(
            activeLabel = "Claude",
            usedPct = 2,
            remainingPct = 98,
            windowShortLabel = "5h",
            resetsIn = "4h",
        )
        assertEquals("98% 5h", formatQuotaPillLabel(fiveHourStatus))

        val monthlyStatus = ActiveQuotaStatus(
            activeLabel = "Kiro",
            usedPct = 12,
            remainingPct = 88,
            windowShortLabel = "mo",
            resetsIn = "12d",
        )
        assertEquals("88% mo", formatQuotaPillLabel(monthlyStatus))

        val highUsageWeekly = ActiveQuotaStatus(
            activeLabel = "Claude",
            usedPct = 82,
            remainingPct = 18,
            windowShortLabel = "wk",
            resetsIn = "14h",
        )
        assertEquals("18% wk · 14h", formatQuotaPillLabel(highUsageWeekly))
    }
}
