package com.neekhar.pccontrol.feature.chat

internal data class PickerAccount(val id: String, val label: String, val signedIn: Boolean)

internal data class ModelSelection(
    val engine: String,
    val instance: String,
    val model: String,
    val effort: String,
    val mode: String = "",
    val fast: Boolean = false,
) {
    fun result(settings: ChatAgentSettings): AgentSelectionResult {
        val base = settings.provider(engine).saved
        val accountChange = instance.takeIf { it.isNotBlank() && it != base.instance }
        val modelChange = model.takeIf { it != base.model }
        val effortChange = effort.takeIf { it.isNotBlank() && it != base.effort }
        val modeChange = mode.takeIf { it != base.mode }
        val speedChange = fast.takeIf { it != base.fast }
        val patch = when {
            this == base -> ChatAgentSettingsPatch()
            engine == ChatEngines.CLAUDE -> ChatAgentSettingsPatch(
                claude = ClaudeSettingsPatch(modelChange, effortChange),
            )
            engine == ChatEngines.GEMINI -> ChatAgentSettingsPatch(
                gemini = GeminiSettingsPatch(accountChange, modelChange, effortChange),
            )
            engine == ChatEngines.KIRO -> ChatAgentSettingsPatch(
                kiro = KiroSettingsPatch(accountChange, modelChange, effortChange, modeChange),
            )
            else -> ChatAgentSettingsPatch(
                codex = CodexSettingsPatch(
                    instanceId = accountChange,
                    model = modelChange,
                    reasoningEffort = effortChange,
                    fastMode = speedChange,
                    serviceTier = speedChange?.let { if (it) "priority" else "default" },
                ),
            )
        }
        return AgentSelectionResult(engine, patch)
    }
}

internal data class PickerProvider(
    val saved: ModelSelection,
    val models: List<AgentModelOption>,
    val accounts: List<PickerAccount>,
    val defaultEfforts: List<String>,
) {
    val name get() = ChatLogic.formatEngineLabel(saved.engine)

    fun efforts(model: String) = models.find { it.id == model }?.efforts?.takeIf { it.isNotEmpty() } ?: defaultEfforts

    fun accountLabel(account: PickerAccount): String =
        if (accounts.any { it.id != account.id && it.label == account.label }) {
            "${account.label} · ${account.id}"
        } else account.label

    fun selectModel(draft: ModelSelection, id: String): ModelSelection {
        val choices = efforts(id)
        val nextEffort = listOf(draft.effort, saved.effort, "medium").firstOrNull { it in choices }
            ?: choices.firstOrNull() ?: saved.effort
        return draft.copy(model = id, effort = nextEffort)
    }

    fun modelLabel(draft: ModelSelection) = ChatLogic.formatComposerChipLabel(
        draft.engine, draft.model, models.find { it.id == draft.model }?.label,
        draft.effort.takeIf { it in efforts(draft.model) },
    )

    fun summary(draft: ModelSelection): String = listOfNotNull(
        name,
        accounts.find { it.id == draft.instance }?.let(::accountLabel) ?: draft.instance.takeIf { it.isNotBlank() },
        modelLabel(draft),
        ChatLogic.shortModeLabel(draft.mode).takeIf { it.isNotBlank() },
        if (draft.engine == ChatEngines.CODEX) (if (draft.fast) "Fast" else "Standard") else null,
    ).joinToString(" · ")
}

internal fun ChatAgentSettings.provider(engine: String): PickerProvider = when (engine) {
    ChatEngines.GEMINI -> with(gemini) {
        PickerProvider(
            ModelSelection(engine, instanceId, model, thoughtLevel), models,
            instances.map { PickerAccount(it.id, it.label.ifBlank { it.id }, it.signedIn) }, efforts,
        )
    }
    ChatEngines.KIRO -> with(kiro) {
        PickerProvider(
            ModelSelection(engine, instanceId, model, reasoningEffort, mode), models,
            instances.map { PickerAccount(it.id, it.label.ifBlank { it.id }, it.signedIn) }, emptyList(),
        )
    }
    ChatEngines.CODEX -> with(codex) {
        PickerProvider(
            ModelSelection(engine, instanceId, model, reasoningEffort, fast = fastMode || serviceTier == "priority"),
            models, instances.map { PickerAccount(it.id, it.label.ifBlank { it.id }, it.signedIn) }, efforts,
        )
    }
    else -> with(claude) {
        PickerProvider(ModelSelection(ChatEngines.CLAUDE, account.orEmpty(), model, effort), models, emptyList(), efforts)
    }
}
