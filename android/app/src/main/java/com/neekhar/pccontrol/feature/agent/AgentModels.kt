package com.neekhar.pccontrol.feature.agent

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class AgentOption(
    val id: String,
    val label: String,
    val model: String = "",
)

@Serializable
data class AgentState(
    val engine: String = "claude", // "claude" | "gemini" | "kiro" | "codex"
    @SerialName("claude_active") val claudeActive: Boolean = false,
    @SerialName("gemini_active") val geminiActive: Boolean = false,
    @SerialName("kiro_active") val kiroActive: Boolean = false,
    @SerialName("codex_active") val codexActive: Boolean = false,
    val available: Boolean = false,
    val switching: Boolean = false,
    val options: List<AgentOption> = emptyList(),
)

@Serializable
data class SetAgentEngineRequest(
    val engine: String,
)

@Serializable
data class AgentModelOption(
    val id: String,
    val label: String,
    val efforts: List<String>? = null,
    @SerialName("supports_fast_mode") val supportsFastMode: Boolean = false,
)

@Serializable
data class GeminiInstanceOption(
    val id: String,
    val label: String,
    @SerialName("signed_in") val signedIn: Boolean = false,
    val email: String? = null,
)

@Serializable
data class KiroInstanceOption(
    val id: String,
    val label: String,
    @SerialName("signed_in") val signedIn: Boolean = false,
    val email: String? = null,
)

@Serializable
data class CodexInstanceOption(
    val id: String,
    val label: String,
    @SerialName("signed_in") val signedIn: Boolean = false,
    val email: String? = null,
)

@Serializable
data class UsageAlertsConfig(
    val enabled: Boolean = true,
    @SerialName("five_hour_pct") val fiveHourPct: Int = 20,
    @SerialName("weekly_pct") val weeklyPct: Int = 15,
)

@Serializable
data class ClaudeSettings(
    val account: String? = null,
    val model: String = "",
    val effort: String = "",
    val models: List<AgentModelOption> = emptyList(),
    val efforts: List<String> = emptyList(),
)

@Serializable
data class GeminiSettings(
    @SerialName("instance_id") val instanceId: String = "",
    val model: String = "",
    @SerialName("thought_level") val thoughtLevel: String = "",
    @SerialName("auto_rotate") val autoRotate: Boolean = false,
    val instances: List<GeminiInstanceOption> = emptyList(),
    val models: List<AgentModelOption> = emptyList(),
    val efforts: List<String> = emptyList(),
)

@Serializable
data class KiroSettings(
    @SerialName("instance_id") val instanceId: String = "kiro",
    val model: String = "default",
    @SerialName("reasoning_effort") val reasoningEffort: String = "medium",
    val mode: String = "vibe",
    val instances: List<KiroInstanceOption> = emptyList(),
    val models: List<AgentModelOption> = emptyList(),
    val efforts: List<String> = emptyList(),
    val modes: List<String> = emptyList(),
)

@Serializable
data class CodexSettings(
    @SerialName("instance_id") val instanceId: String = "codex",
    val model: String = "gpt-6.3-astra",
    @SerialName("reasoning_effort") val reasoningEffort: String = "medium",
    @SerialName("fast_mode") val fastMode: Boolean = false,
    @SerialName("service_tier") val serviceTier: String = "default",
    val instances: List<CodexInstanceOption> = emptyList(),
    val models: List<AgentModelOption> = emptyList(),
    val efforts: List<String> = emptyList(),
    @SerialName("service_tiers") val serviceTiers: List<String> = emptyList(),
)

@Serializable
data class AgentSettings(
    val claude: ClaudeSettings = ClaudeSettings(),
    val gemini: GeminiSettings = GeminiSettings(),
    val kiro: KiroSettings = KiroSettings(),
    val codex: CodexSettings = CodexSettings(),
    @SerialName("usage_alerts") val usageAlerts: UsageAlertsConfig? = null,
    @SerialName("t3_captains_enabled") val t3CaptainsEnabled: Boolean = false,
)

@Serializable
data class ClaudePatch(
    val model: String? = null,
    val effort: String? = null,
)

@Serializable
data class GeminiPatch(
    @SerialName("instance_id") val instanceId: String? = null,
    val model: String? = null,
    @SerialName("thought_level") val thoughtLevel: String? = null,
    @SerialName("auto_rotate") val autoRotate: Boolean? = null,
)

@Serializable
data class KiroPatch(
    @SerialName("instance_id") val instanceId: String? = null,
    val model: String? = null,
    @SerialName("reasoning_effort") val reasoningEffort: String? = null,
    val mode: String? = null,
)

@Serializable
data class CodexPatch(
    @SerialName("instance_id") val instanceId: String? = null,
    val model: String? = null,
    @SerialName("reasoning_effort") val reasoningEffort: String? = null,
    @SerialName("fast_mode") val fastMode: Boolean? = null,
    @SerialName("service_tier") val serviceTier: String? = null,
)

@Serializable
data class UsageAlertsPatch(
    val enabled: Boolean? = null,
    @SerialName("five_hour_pct") val fiveHourPct: Int? = null,
    @SerialName("weekly_pct") val weeklyPct: Int? = null,
)

@Serializable
data class AgentSettingsPatch(
    val claude: ClaudePatch? = null,
    val gemini: GeminiPatch? = null,
    val kiro: KiroPatch? = null,
    val codex: CodexPatch? = null,
    @SerialName("usage_alerts") val usageAlerts: UsageAlertsPatch? = null,
    @SerialName("t3_captains_enabled") val t3CaptainsEnabled: Boolean? = null,
)

@Serializable
data class ResetAgentResponse(
    val ok: Boolean = false,
    val message: String = "",
)
