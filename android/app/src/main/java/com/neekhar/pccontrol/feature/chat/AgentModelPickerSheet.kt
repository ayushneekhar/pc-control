package com.neekhar.pccontrol.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.ui.PcBottomSheet
import com.neekhar.pccontrol.core.ui.PcButton

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AgentModelPickerSheet(
    engine: String,
    settings: ChatAgentSettings?,
    loading: Boolean,
    loadError: String?,
    applying: Boolean,
    applyError: String?,
    onRetryLoad: () -> Unit,
    onApply: (AgentSelectionResult) -> Unit,
    onOpenAgentSettings: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val focus = LocalFocusManager.current
    var searchQuery by remember { mutableStateOf("") }

    PcBottomSheet(
        onDismissRequest = onDismiss,
        contentPadding = PaddingValues(top = 4.dp, bottom = 16.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
        ) {
            // Top bar: T3 Code-style "Find a model" search input + Settings gear icon
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 4.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.bg)
                        .border(0.5.dp, colors.hairline, RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Search,
                        contentDescription = null,
                        tint = colors.textFaint,
                        modifier = Modifier.size(18.dp),
                    )
                    Box(
                        contentAlignment = Alignment.CenterStart,
                        modifier = Modifier.weight(1f),
                    ) {
                        if (searchQuery.isEmpty()) {
                            Text(
                                text = "Find a model",
                                color = colors.textFaint,
                                style = type.body,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        BasicTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            singleLine = true,
                            enabled = settings != null,
                            textStyle = type.body.copy(color = colors.text),
                            cursorBrush = SolidColor(colors.accent),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (applying) {
                        CircularProgressIndicator(
                            color = colors.accent,
                            strokeWidth = 1.8.dp,
                            modifier = Modifier.size(14.dp),
                        )
                    } else if (searchQuery.isNotEmpty()) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(24.dp)
                                .clip(CircleShape)
                                .clickable { searchQuery = "" },
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Clear search",
                                tint = colors.textFaint,
                                modifier = Modifier.size(15.dp),
                            )
                        }
                    }
                }

                if (onOpenAgentSettings != null) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(colors.surfaceRaised)
                            .clickable {
                                onDismiss()
                                onOpenAgentSettings()
                            },
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Settings,
                            contentDescription = "Agent settings",
                            tint = colors.textDim,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }

            Spacer(Modifier.height(8.dp))

            when {
                settings == null && loading -> {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 36.dp),
                    ) {
                        CircularProgressIndicator(
                            color = colors.accent,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(22.dp),
                        )
                        Text(
                            text = "Loading providers…",
                            color = colors.textDim,
                            fontSize = 13.5.sp,
                        )
                    }
                }

                settings == null && loadError != null -> {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp, vertical = 16.dp),
                    ) {
                        PickerErrorBanner(title = "Could not load models", detail = loadError)
                        PickerRetryButton(onClick = onRetryLoad)
                    }
                }

                settings != null -> {
                    PickerBody(
                        engine = engine,
                        settings = settings,
                        searchQuery = searchQuery,
                        clearSearch = {
                            searchQuery = ""
                            focus.clearFocus()
                        },
                        applying = applying,
                        loading = loading,
                        applyError = applyError,
                        onApply = onApply,
                    )
                }
            }
        }
    }
}

@Composable
private fun PickerBody(
    engine: String,
    settings: ChatAgentSettings,
    searchQuery: String,
    clearSearch: () -> Unit,
    applying: Boolean,
    loading: Boolean,
    applyError: String?,
    onApply: (AgentSelectionResult) -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val haptic = LocalHapticFeedback.current

    val providers = remember(settings) {
        listOf(ChatEngines.CLAUDE, ChatEngines.GEMINI, ChatEngines.KIRO, ChatEngines.CODEX)
            .associateWith { settings.provider(it) }
    }
    val current = providers.getValue(ChatEngines.normalize(engine))
    // Follow a refreshed cache until the first edit. Keep an edited draft through failures.
    var edited by remember { mutableStateOf<ModelSelection?>(null) }
    val draft = edited ?: current.saved
    val provider = providers.getValue(draft.engine)
    val account = provider.accounts.find { it.id == draft.instance }
    val signedIn = provider.accounts.isEmpty() || account?.signedIn == true
    val model = provider.models.find { it.id == draft.model }
    val query = searchQuery.trim()
    val scroll = rememberScrollState()
    LaunchedEffect(draft.engine, query) { scroll.scrollTo(0) }
    val result = draft.result(settings)
    val changed = draft.engine != current.saved.engine || !result.patch.isEmpty

    fun stage(selection: ModelSelection) {
        if (applying) return
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        edited = selection
    }

    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f, fill = false).verticalScroll(scroll),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text("Current · ${current.summary(current.saved)}", style = type.caption)
            Text("Shared across chats", style = type.caption)
            if (query.isEmpty()) {
                PickerChoices(providers.keys.toList(), draft.engine, ChatLogic::formatEngineLabel) { next ->
                    if (next != draft.engine) stage(providers.getValue(next).saved)
                }
                if (provider.accounts.isNotEmpty()) {
                    Text("Account", style = type.sectionLabel)
                    provider.accounts.forEach { option ->
                        ModelRadioRow(
                            label = provider.accountLabel(option) + if (option.signedIn) "" else " · Signed out",
                            selected = option.id == draft.instance,
                            enabled = option.signedIn && !applying,
                            onClick = { stage(draft.copy(instance = option.id)) },
                        )
                    }
                }
                if (!signedIn) {
                    Text("Choose a signed-in account or check Agent settings.", style = type.caption, color = colors.warn)
                }
                val efforts = provider.efforts(draft.model)
                if (efforts.isNotEmpty()) {
                    Text("Reasoning effort", style = type.sectionLabel)
                    PickerChoices(efforts, draft.effort, ChatLogic::shortEffortLabel) { stage(draft.copy(effort = it)) }
                }
                if (draft.engine == ChatEngines.KIRO && settings.kiro.modes.isNotEmpty()) {
                    Text("Mode", style = type.sectionLabel)
                    PickerChoices(settings.kiro.modes, draft.mode, ChatLogic::shortModeLabel) { stage(draft.copy(mode = it)) }
                }
                if (draft.engine == ChatEngines.CODEX && (model?.supportsFastMode == true || settings.codex.serviceTiers.isNotEmpty())) {
                    Text("Speed", style = type.sectionLabel)
                    PickerChoices(listOf("Standard", "Fast"), if (draft.fast) "Fast" else "Standard", { it }) {
                        stage(draft.copy(fast = it == "Fast"))
                    }
                }
            }

            val groups = if (query.isBlank()) listOf(provider) else providers.values
            var anyMatches = false
            for (group in groups) {
                val matches = group.models.filter {
                    group.name.contains(query, true) || it.label.contains(query, true) || it.id.contains(query, true)
                }
                if (matches.isEmpty()) continue
                anyMatches = true
                Text(if (query.isBlank()) "Model" else group.name, style = type.sectionLabel)
                Column(Modifier.clip(RoundedCornerShape(12.dp)).background(colors.bg)) {
                    for (option in matches) {
                        ModelRadioRow(
                            label = option.label,
                            selected = group == provider && option.id == draft.model,
                            enabled = !applying,
                            onClick = {
                                val base = if (group == provider) draft else group.saved
                                stage(group.selectModel(base, option.id))
                                clearSearch()
                            },
                        )
                    }
                }
            }
            if (!anyMatches) {
                Text(if (query.isBlank()) "No models available" else "No matching models", style = type.body, color = colors.textDim)
            }
        }
        HorizontalDivider(color = colors.hairline)
        if (!applyError.isNullOrBlank()) {
            Text(applyError, color = colors.bad, style = type.caption, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Text("Proposed · ${provider.summary(draft)}", style = type.body, color = colors.text)
        PcButton(
            label = "Use ${provider.modelLabel(draft)}",
            enabled = changed && signedIn && model != null && !loading,
            busy = applying,
            modifier = Modifier.fillMaxWidth(),
            onClick = { onApply(result) },
        )
    }
}

@Composable
private fun PickerChoices(
    choices: List<String>,
    selected: String,
    label: (String) -> String,
    onSelect: (String) -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for (choice in choices) {
            val active = choice == selected
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (active) colors.surfaceRaised else colors.bg)
                    .selectable(selected = active, onClick = { onSelect(choice) })
                    .heightIn(min = 48.dp)
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(label(choice), style = type.chip, color = if (active) colors.accent else colors.textDim)
            }
        }
    }
}

@Composable
private fun ModelRadioRow(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalPcColors.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, enabled = enabled, onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        RadioCheckmark(selected = selected)
        Text(
            text = label,
            color = if (selected) colors.text else colors.textDim,
            fontSize = 14.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun RadioCheckmark(selected: Boolean) {
    val colors = LocalPcColors.current
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(18.dp)
            .clip(CircleShape)
            .then(
                if (selected) {
                    Modifier.background(colors.accent)
                } else {
                    Modifier.border(1.5.dp, colors.hairline, CircleShape)
                },
            ),
    ) {
        if (selected) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = "Selected",
                tint = colors.onAccent,
                modifier = Modifier.size(12.dp),
            )
        }
    }
}

@Composable
private fun PickerErrorBanner(title: String, detail: String?) {
    val colors = LocalPcColors.current
    Row(
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(colors.badSoft)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Icon(
            imageVector = Icons.Rounded.ErrorOutline,
            contentDescription = null,
            tint = colors.bad,
            modifier = Modifier.size(18.dp),
        )
        Column(verticalArrangement = Arrangement.spacedBy(2.dp), modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = colors.bad,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
            )
            if (!detail.isNullOrBlank()) {
                Text(
                    text = detail,
                    color = colors.textDim,
                    fontSize = 12.5.sp,
                )
            }
        }
    }
}

@Composable
private fun PickerRetryButton(onClick: () -> Unit) {
    val colors = LocalPcColors.current
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(colors.surfaceRaised)
            .clickable(onClick = onClick),
    ) {
        Text(
            text = "Retry",
            color = colors.text,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}
