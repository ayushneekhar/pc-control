package com.neekhar.pccontrol.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.BookmarkAdd
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Compress
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.FactCheck
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SmartToy
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.MonoTextStyle
import com.neekhar.pccontrol.core.ui.pcHoverHighlight

enum class SlashCommandAction {
    NEW_CHAT,
    SEND_LITERAL,
    INSERT_TEMPLATE,
    OPEN_USAGE,
    SWITCH_CLAUDE,
    SWITCH_GEMINI,
    SWITCH_KIRO,
    SWITCH_CODEX,
    OPEN_SEARCH,
    STOP_GENERATION,
    STASH_DRAFT,
}

@Immutable
data class SlashCommandSpec(
    val command: String,
    val description: String,
    val icon: ImageVector,
    val action: SlashCommandAction,
    val templateText: String = "",
    val aliases: List<String> = emptyList(),
)

object SlashCommands {
    val ALL: List<SlashCommandSpec> = listOf(
        SlashCommandSpec(
            command = "/new",
            description = "Start a fresh conversation session",
            icon = Icons.Rounded.EditNote,
            action = SlashCommandAction.NEW_CHAT,
            aliases = listOf("reset", "clear"),
        ),
        SlashCommandSpec(
            command = "/compact",
            description = "Summarize and compact the current context",
            icon = Icons.Rounded.Compress,
            action = SlashCommandAction.SEND_LITERAL,
            templateText = "/compact",
        ),
        SlashCommandSpec(
            command = "/status",
            description = "Check active agent, thread, and server status",
            icon = Icons.Rounded.Info,
            action = SlashCommandAction.SEND_LITERAL,
            templateText = "/status",
        ),
        SlashCommandSpec(
            command = "/usage",
            description = "Inspect AI quota & account usage",
            icon = Icons.Rounded.Speed,
            action = SlashCommandAction.OPEN_USAGE,
            aliases = listOf("quota", "limits"),
        ),
        SlashCommandSpec(
            command = "/plan",
            description = "Request a step-by-step plan before changes",
            icon = Icons.Rounded.FactCheck,
            action = SlashCommandAction.INSERT_TEMPLATE,
            templateText = "Propose a step-by-step plan before making changes: ",
        ),
        SlashCommandSpec(
            command = "/schedule",
            description = "Schedule a one-time or recurring task",
            icon = Icons.Rounded.Schedule,
            action = SlashCommandAction.INSERT_TEMPLATE,
            templateText = "/schedule ",
            aliases = listOf("cron", "timer"),
        ),
        SlashCommandSpec(
            command = "/claude",
            description = "Switch active engine to Claude",
            icon = Icons.Rounded.SmartToy,
            action = SlashCommandAction.SWITCH_CLAUDE,
            aliases = listOf("anthropic"),
        ),
        SlashCommandSpec(
            command = "/gemini",
            description = "Switch active engine to Antigravity / Gemini",
            icon = Icons.Rounded.AutoAwesome,
            action = SlashCommandAction.SWITCH_GEMINI,
            aliases = listOf("antigravity", "google"),
        ),
        SlashCommandSpec(
            command = "/kiro",
            description = "Switch active engine to Kiro",
            icon = Icons.Rounded.Terminal,
            action = SlashCommandAction.SWITCH_KIRO,
            aliases = listOf("aws", "kiro-cli"),
        ),
        SlashCommandSpec(
            command = "/codex",
            description = "Switch active engine to Codex",
            icon = Icons.Rounded.Code,
            action = SlashCommandAction.SWITCH_CODEX,
            aliases = listOf("openai", "gpt", "chatgpt"),
        ),
        SlashCommandSpec(
            command = "/search",
            description = "Search message history",
            icon = Icons.Rounded.Search,
            action = SlashCommandAction.OPEN_SEARCH,
            aliases = listOf("find"),
        ),
        SlashCommandSpec(
            command = "/stop",
            description = "Interrupt the currently running response",
            icon = Icons.Rounded.Stop,
            action = SlashCommandAction.STOP_GENERATION,
            aliases = listOf("cancel", "abort"),
        ),
        SlashCommandSpec(
            command = "/stash",
            description = "Save current draft to stash for later",
            icon = Icons.Rounded.BookmarkAdd,
            action = SlashCommandAction.STASH_DRAFT,
        ),
    )

    /** Commands that do not touch models, usage or the admin's scheduler. */
    private val MEMBER_COMMANDS = setOf("/new", "/plan", "/search", "/stop", "/stash")

    /**
     * Returns filtered slash commands when [draft] begins with `/` on a single token (no spaces/newlines),
     * or an empty list if the slash command picker should stay hidden.
     */
    fun match(draft: String, running: Boolean, isMember: Boolean = false): List<SlashCommandSpec> {
        if (!draft.startsWith("/")) return emptyList()
        if (draft.contains('\n') || draft.contains(' ')) return emptyList()
        val query = draft.removePrefix("/").lowercase()
        val candidates = ALL.filter { spec ->
            (spec.action != SlashCommandAction.STOP_GENERATION || running) &&
                (!isMember || spec.command in MEMBER_COMMANDS)
        }
        if (query.isEmpty()) return candidates
        return candidates.filter { spec ->
            val name = spec.command.removePrefix("/").lowercase()
            name.startsWith(query) ||
                name.contains(query) ||
                spec.aliases.any { it.startsWith(query) } ||
                spec.description.lowercase().contains(query)
        }
    }
}

@Composable
fun SlashCommandMenu(
    commands: List<SlashCommandSpec>,
    onSelect: (SlashCommandSpec) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (commands.isEmpty()) return
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val haptic = LocalHapticFeedback.current

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.surface)
            .border(0.5.dp, colors.hairline, RoundedCornerShape(16.dp)),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 8.dp),
        ) {
            Text(
                text = "Commands",
                color = colors.textDim,
                style = type.label,
            )
            Text(
                text = "${commands.size}",
                color = colors.textFaint,
                style = type.micro,
            )
        }

        HorizontalDivider(thickness = 0.5.dp, color = colors.hairline)

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 260.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            commands.forEachIndexed { idx, spec ->
                if (idx > 0) {
                    HorizontalDivider(thickness = 0.5.dp, color = colors.hairline)
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .pcHoverHighlight()
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSelect(spec)
                        }
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                ) {
                    Icon(
                        imageVector = spec.icon,
                        contentDescription = null,
                        tint = colors.textDim,
                        modifier = Modifier.size(18.dp),
                    )
                    Column(
                        verticalArrangement = Arrangement.spacedBy(1.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            text = spec.command,
                            color = colors.accent,
                            style = MonoTextStyle.copy(fontWeight = FontWeight.Medium),
                            maxLines = 1,
                        )
                        Text(
                            text = spec.description,
                            color = colors.textDim,
                            style = type.caption,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}
