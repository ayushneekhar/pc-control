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
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.pcHoverHighlight
import kotlinx.serialization.json.JsonObject

/**
 * Interactive T3-style question card rendered above the composer when the active agent
 * asks the user a pending single-select, multi-select, or free-form question.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PendingQuestionCard(
    request: PendingUserRequest,
    submitting: Boolean,
    onSubmit: (request: PendingUserRequest, answers: JsonObject) -> Unit,
    onDismiss: (requestKey: String) -> Unit,
    modifier: Modifier = Modifier,
    pendingCount: Int = 1,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val haptic = LocalHapticFeedback.current

    // Keyed by question.key -> selected option values
    val selections = remember(request.requestId) { mutableStateMapOf<String, Set<String>>() }
    // Keyed by question.key -> whether custom "Other" text input is active
    val otherActive = remember(request.requestId) { mutableStateMapOf<String, Boolean>() }
    // Keyed by question.key -> custom "Other" text state (state-based for native IME swipe & autocorrect)
    val otherStates = remember(request.requestId) {
        request.questions.associate { it.key to TextFieldState() }
    }

    fun customFor(q: PendingQuestion): String {
        val useOther = otherActive[q.key] == true || q.options.isEmpty()
        return if (useOther) otherStates[q.key]?.text?.toString()?.trim().orEmpty() else ""
    }

    fun answerFor(q: PendingQuestion): String {
        val picked = selections[q.key].orEmpty().toMutableList()
        val custom = customFor(q)
        if (custom.isNotEmpty()) {
            picked.add(custom)
        }
        return picked.distinct().joinToString(", ")
    }

    val answeredCount = request.questions.count { answerFor(it).isNotBlank() }
    val canSubmit = !submitting && answeredCount > 0 &&
        (request.questions.size == 1 || answeredCount == request.questions.size)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.surface)
            .border(0.5.dp, colors.hairline, RoundedCornerShape(16.dp)),
    ) {
        // Header strip
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 8.dp, top = 11.dp, bottom = 9.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(colors.accent),
            )
            Text(
                text = request.title?.takeIf { it.isNotBlank() }
                    ?: if (request.questions.size == 1) {
                        request.questions[0].header?.takeIf { it.isNotBlank() } ?: "Question"
                    } else {
                        "Questions"
                    },
                color = colors.text,
                style = type.cardTitle.copy(fontWeight = FontWeight.SemiBold),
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
            if (request.questions.size > 1) {
                Text(
                    text = "$answeredCount / ${request.questions.size}",
                    color = colors.textDim,
                    style = type.micro.tabular(),
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(colors.surfaceRaised)
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(30.dp)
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

        HorizontalDivider(thickness = 0.5.dp, color = colors.hairline)

        // Scrollable questions list (capped height so composer & chat stay usable)
        Column(
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 300.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 12.dp),
        ) {
            request.questions.forEachIndexed { idx, q ->
                if (idx > 0) {
                    HorizontalDivider(thickness = 0.5.dp, color = colors.hairline)
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!q.header.isNullOrBlank() && request.questions.size > 1) {
                        Text(
                            text = q.header,
                            color = colors.textDim,
                            style = type.label,
                        )
                    }
                    Text(
                        text = q.question,
                        color = colors.text,
                        style = type.body.copy(fontWeight = FontWeight.Medium),
                    )
                    if (q.multiSelect && q.options.isNotEmpty()) {
                        Text(
                            text = "Select one or more",
                            color = colors.textFaint,
                            style = type.micro,
                        )
                    }

                    val selectedSet = selections[q.key].orEmpty()
                    val hasDescriptions = q.options.any { !it.description.isNullOrBlank() }

                    if (q.options.isNotEmpty()) {
                        if (hasDescriptions) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                for (opt in q.options) {
                                    val isSelected = opt.value in selectedSet
                                    QuestionOptionRow(
                                        option = opt,
                                        selected = isSelected,
                                        enabled = !submitting,
                                        onClick = {
                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            if (q.multiSelect) {
                                                selections[q.key] = if (isSelected) {
                                                    selectedSet - opt.value
                                                } else {
                                                    selectedSet + opt.value
                                                }
                                            } else {
                                                selections[q.key] = setOf(opt.value)
                                                otherActive[q.key] = false
                                            }
                                        },
                                    )
                                }
                            }
                        } else {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                for (opt in q.options) {
                                    val isSelected = opt.value in selectedSet
                                    QuestionOptionPill(
                                        label = opt.label,
                                        selected = isSelected,
                                        enabled = !submitting,
                                        onClick = {
                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            if (q.multiSelect) {
                                                selections[q.key] = if (isSelected) {
                                                    selectedSet - opt.value
                                                } else {
                                                    selectedSet + opt.value
                                                }
                                            } else {
                                                selections[q.key] = setOf(opt.value)
                                                otherActive[q.key] = false
                                            }
                                        },
                                    )
                                }

                                // Built-in "Other" pill toggle
                                val isOtherOpen = otherActive[q.key] == true
                                if (q.allowCustomAnswer) QuestionOptionPill(
                                    label = "Other",
                                    selected = isOtherOpen,
                                    enabled = !submitting,
                                    leadingEdit = true,
                                    onClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        val nextOpen = !isOtherOpen
                                        otherActive[q.key] = nextOpen
                                        if (nextOpen && !q.multiSelect) {
                                            selections[q.key] = emptySet()
                                        }
                                    },
                                )
                            }
                        }

                        if (hasDescriptions && q.allowCustomAnswer) {
                            val isOtherOpen = otherActive[q.key] == true
                            QuestionOptionPill(
                                label = "Other…",
                                selected = isOtherOpen,
                                enabled = !submitting,
                                leadingEdit = true,
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    val nextOpen = !isOtherOpen
                                    otherActive[q.key] = nextOpen
                                    if (nextOpen && !q.multiSelect) {
                                        selections[q.key] = emptySet()
                                    }
                                },
                            )
                        }
                    }

                    // Custom "Other" or free-form answer field
                    val showTextField = q.options.isEmpty() || otherActive[q.key] == true
                    WorkLogExpandVisibility(
                        visible = showTextField,
                        label = "pendingQuestionOtherInput",
                    ) {
                        val otherState = otherStates[q.key] ?: remember(request.requestId, q.key) { TextFieldState() }
                        Box(
                            contentAlignment = Alignment.CenterStart,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(colors.bg)
                                .border(0.5.dp, colors.hairline, RoundedCornerShape(12.dp))
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            BasicTextField(
                                state = otherState,
                                enabled = !submitting,
                                textStyle = type.body.copy(color = colors.text),
                                cursorBrush = SolidColor(colors.accent),
                                keyboardOptions = KeyboardOptions(
                                    capitalization = KeyboardCapitalization.Sentences,
                                    autoCorrectEnabled = true,
                                    keyboardType = KeyboardType.Text,
                                    imeAction = ImeAction.Default,
                                ),
                                lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 1, maxHeightInLines = 4),
                                decorator = { innerTextField ->
                                    Box(modifier = Modifier.fillMaxWidth()) {
                                        if (otherState.text.isEmpty()) {
                                            Text(
                                                text = if (q.options.isEmpty()) "Type your answer…" else "Type custom answer…",
                                                color = colors.textFaint,
                                                style = type.body,
                                            )
                                        }
                                        innerTextField()
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }

        HorizontalDivider(thickness = 0.5.dp, color = colors.hairline)

        // Footer actions
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Spacer(Modifier.weight(1f))
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .height(38.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.surfaceRaised)
                    .pcHoverHighlight(enabled = !submitting)
                    .clickable(enabled = !submitting) { onDismiss(request.key) }
                    .padding(horizontal = 14.dp),
            ) {
                Text(
                    text = "Later",
                    color = colors.textDim,
                    style = type.chip,
                )
            }

            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .height(38.dp)
                    .alpha(if (canSubmit) 1f else 0.45f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (canSubmit) colors.accent else colors.surfaceRaised)
                    .pcHoverHighlight(enabled = canSubmit)
                    .clickable(enabled = canSubmit) {
                        val payload = PendingInputParser.questionAnswers(
                            questions = request.questions,
                            selections = request.questions.associate { it.key to selections[it.key].orEmpty() },
                            customText = request.questions.associate { it.key to customFor(it) },
                        )
                        onSubmit(request, payload)
                    }
                    .padding(horizontal = 16.dp),
            ) {
                if (submitting) {
                    CircularProgressIndicator(
                        color = colors.onAccent,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(16.dp),
                    )
                } else {
                    Text(
                        text = "Submit",
                        color = if (canSubmit) colors.onAccent else colors.textFaint,
                        style = type.chip.copy(fontWeight = FontWeight.SemiBold),
                    )
                }
            }
        }
    }
}

@Composable
private fun QuestionOptionPill(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    leadingEdit: Boolean = false,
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
        } else if (leadingEdit) {
            Icon(
                imageVector = Icons.Rounded.Edit,
                contentDescription = null,
                tint = colors.textDim,
                modifier = Modifier.size(13.dp),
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
            if (!option.description.isNullOrBlank()) {
                Text(
                    text = option.description,
                    color = colors.textDim,
                    style = type.caption,
                )
            }
        }
    }
}
