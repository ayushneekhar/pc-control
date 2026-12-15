package com.neekhar.pccontrol.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.pcHoverHighlight

/**
 * Per-request UI state for the composer-integrated question panel. Hoisted into [ChatComposer]
 * because the composer text box is the custom ("Other") answer and Send advances / submits.
 */
@Stable
class QuestionComposerState {
    /** question.key -> selected option values */
    val selections = mutableStateMapOf<String, Set<String>>()

    /** question.key -> typed answer stashed when navigating away from that question */
    val customText = mutableStateMapOf<String, String>()

    var index by mutableIntStateOf(0)
}

/**
 * T3-style question panel fused onto the top of the composer: compact header, the active
 * question and its options. There is no separate "Other" field; the composer input below is it.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PendingQuestionPanel(
    request: PendingUserRequest,
    state: QuestionComposerState,
    submitting: Boolean,
    canSubmit: Boolean,
    onSubmit: () -> Unit,
    onNavigate: (index: Int) -> Unit,
    onDismiss: (requestKey: String) -> Unit,
    modifier: Modifier = Modifier,
    pendingCount: Int = 1,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val haptic = LocalHapticFeedback.current
    val total = request.questions.size
    val index = state.index.coerceIn(0, (total - 1).coerceAtLeast(0))
    val q = request.questions.getOrNull(index) ?: return
    val isLast = index >= total - 1

    Column(modifier = modifier.fillMaxWidth()) {
        // Compact header: dot · title / "Question 1 of 2" · +N more · Later · ×
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 2.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(colors.accent),
            )
            Text(
                text = if (total > 1) {
                    "Question ${index + 1} of $total"
                } else {
                    q.header?.takeIf { it.isNotBlank() } ?: request.title?.takeIf { it.isNotBlank() } ?: "Question"
                },
                color = colors.textDim,
                style = type.label.tabular(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (pendingCount > 1) {
                Text(
                    text = "+${pendingCount - 1} more",
                    color = colors.textDim,
                    style = type.micro.tabular(),
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(colors.surfaceRaised)
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
            Text(
                text = "Later",
                color = colors.textDim,
                style = type.chip,
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .pcHoverHighlight(enabled = !submitting)
                    .clickable(enabled = !submitting) { onDismiss(request.key) }
                    .padding(horizontal = 8.dp, vertical = 8.dp),
            )
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .pcHoverHighlight(enabled = !submitting)
                    .clickable(enabled = !submitting) { onDismiss(request.key) },
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Dismiss question",
                    tint = colors.textDim,
                    modifier = Modifier.size(16.dp),
                )
            }
        }

        // Active question + options (capped height so the chat stays usable)
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 280.dp)
                .verticalScroll(rememberScrollState())
                .padding(start = 14.dp, end = 14.dp, top = 2.dp, bottom = 10.dp),
        ) {
            if (total > 1 && !q.header.isNullOrBlank()) {
                Text(text = q.header, color = colors.textFaint, style = type.micro)
            }
            Text(
                text = q.question,
                color = colors.text,
                style = type.body.copy(fontWeight = FontWeight.Medium),
            )
            if (q.multiSelect && q.options.isNotEmpty()) {
                Text(text = "Select one or more", color = colors.textFaint, style = type.micro)
            }

            val selectedSet = state.selections[q.key].orEmpty()
            val onPick: (PendingQuestionOption) -> Unit = { opt ->
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                val isSelected = opt.value in selectedSet
                state.selections[q.key] = when {
                    q.multiSelect && isSelected -> selectedSet - opt.value
                    q.multiSelect -> selectedSet + opt.value
                    isSelected -> emptySet()
                    else -> setOf(opt.value)
                }
            }
            val hasDescriptions = q.options.any { QuestionComposerLogic.showDescription(it) }
            if (hasDescriptions) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (opt in q.options) {
                        QuestionOptionRow(
                            option = opt,
                            selected = opt.value in selectedSet,
                            enabled = !submitting,
                            onClick = { onPick(opt) },
                        )
                    }
                }
            } else if (q.options.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    for (opt in q.options) {
                        QuestionOptionPill(
                            label = opt.label,
                            selected = opt.value in selectedSet,
                            enabled = !submitting,
                            onClick = { onPick(opt) },
                        )
                    }
                }
            }

            // Prev / Next-or-Submit (Send in the composer does the same)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (index > 0) {
                    Text(
                        text = "Prev",
                        color = colors.textDim,
                        style = type.chip,
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(colors.surfaceRaised)
                            .pcHoverHighlight(enabled = !submitting)
                            .clickable(enabled = !submitting) { onNavigate(index - 1) }
                            .padding(horizontal = 12.dp, vertical = 7.dp),
                    )
                }
                Spacer(Modifier.weight(1f))
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .height(32.dp)
                        .alpha(if (canSubmit || submitting) 1f else 0.45f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (canSubmit) colors.accent else colors.surfaceRaised)
                        .pcHoverHighlight(enabled = canSubmit)
                        .clickable(enabled = canSubmit, onClick = onSubmit)
                        .padding(horizontal = 14.dp),
                ) {
                    if (submitting) {
                        CircularProgressIndicator(
                            color = colors.accent,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(14.dp),
                        )
                    } else {
                        Text(
                            text = if (isLast) "Submit" else "Next",
                            color = if (canSubmit) colors.onAccent else colors.textFaint,
                            style = type.chip.copy(fontWeight = FontWeight.SemiBold),
                        )
                    }
                }
            }
        }
    }
}

/** Tiny pill shown above the composer after `Later` / `×` while the question is still unanswered. */
@Composable
fun PendingQuestionReopenPill(
    request: PendingUserRequest,
    onReopen: (requestKey: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val label = request.questions.firstOrNull()?.header?.takeIf { it.isNotBlank() }
        ?: request.title?.takeIf { it.isNotBlank() }
        ?: "Question"
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .background(colors.surface)
            .border(0.5.dp, colors.hairline, RoundedCornerShape(999.dp))
            .pcHoverHighlight()
            .clickable { onReopen(request.key) }
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(colors.accent),
        )
        Text(
            text = "Pending: $label",
            color = colors.textDim,
            style = type.micro,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        Text(
            text = "Answer",
            color = colors.accent,
            style = type.micro.copy(fontWeight = FontWeight.SemiBold),
        )
    }
}

@Composable
private fun QuestionOptionPill(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(if (selected) colors.accentSoft else colors.surfaceRaised)
            .border(
                width = if (selected) 1.dp else 0.5.dp,
                color = if (selected) colors.accent else colors.hairline,
                shape = RoundedCornerShape(999.dp),
            )
            .pcHoverHighlight(enabled = enabled)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        if (selected) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = null,
                tint = colors.accent,
                modifier = Modifier.size(14.dp),
            )
        }
        Text(
            text = label,
            color = if (selected) colors.accent else colors.text,
            style = type.chip,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun QuestionOptionRow(
    option: PendingQuestionOption,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) colors.accentSoft else colors.surfaceRaised)
            .border(
                width = if (selected) 1.dp else 0.5.dp,
                color = if (selected) colors.accent else colors.hairline,
                shape = RoundedCornerShape(12.dp),
            )
            .pcHoverHighlight(enabled = enabled)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(18.dp)
                .clip(CircleShape)
                .background(if (selected) colors.accent else colors.bg)
                .border(1.dp, if (selected) colors.accent else colors.textFaint, CircleShape),
        ) {
            if (selected) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    tint = colors.onAccent,
                    modifier = Modifier.size(12.dp),
                )
            }
        }
        Column(
            verticalArrangement = Arrangement.spacedBy(2.dp),
            modifier = Modifier.weight(1f),
        ) {
            Text(
                text = option.label,
                color = if (selected) colors.accent else colors.text,
                style = type.body.copy(fontWeight = FontWeight.Medium),
            )
            if (QuestionComposerLogic.showDescription(option)) {
                Text(
                    text = option.description.orEmpty(),
                    color = colors.textDim,
                    style = type.caption,
                )
            }
        }
    }
}
