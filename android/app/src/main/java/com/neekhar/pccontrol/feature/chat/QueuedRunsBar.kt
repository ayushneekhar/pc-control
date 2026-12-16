package com.neekhar.pccontrol.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import com.neekhar.pccontrol.core.platform.MarkdownStripper
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.pcHoverHighlight

@Composable
fun QueuedRunsBar(
    items: List<QueuedRunItem>,
    busyIds: Set<String>,
    onEditRun: (QueuedRunItem, String?) -> Unit,
    onCancelRun: (QueuedRunItem) -> Unit,
    onSteerRun: (QueuedRunItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (items.isEmpty()) return
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val haptic = LocalHapticFeedback.current

    var expanded by remember { mutableStateOf(true) }
    var editingId by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.surface)
            .border(0.5.dp, colors.hairline, RoundedCornerShape(16.dp)),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .pcHoverHighlight()
                .clickable { expanded = !expanded }
                .padding(horizontal = 14.dp, vertical = 9.dp),
        ) {
            Text(
                text = if (items.size == 1) "1 queued follow-up" else "${items.size} queued follow-ups",
                color = colors.text,
                style = type.label.tabular().copy(fontWeight = FontWeight.Medium),
                modifier = Modifier.weight(1f),
            )
            Icon(
                imageVector = if (expanded) Icons.Rounded.KeyboardArrowDown else Icons.Rounded.KeyboardArrowUp,
                contentDescription = if (expanded) "Collapse queue" else "Expand queue",
                tint = colors.textDim,
                modifier = Modifier.size(16.dp),
            )
        }

        WorkLogExpandVisibility(
            visible = expanded,
            label = "queuedRunsExpand",
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                items.forEachIndexed { idx, item ->
                    val isBusy = item.id in busyIds || item.localMessage?.optimistic == true
                    val isInlineEditing = editingId == item.id && item.source == QueuedRunSource.T3_QUEUE
                    HorizontalDivider(thickness = 0.5.dp, color = colors.hairline)

                    Column(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                    ) {
                        if (isInlineEditing) {
                            key(item.id) {
                                QueuedInlineEditor(
                                    initialText = item.text,
                                    busy = isBusy,
                                    onCancel = { editingId = null },
                                    onSave = { updated ->
                                        editingId = null
                                        onEditRun(item, updated)
                                    },
                                )
                            }
                        } else {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = "${idx + 1}",
                                    color = colors.textFaint,
                                    style = type.micro.tabular(),
                                )
                                val preview = remember(item.text, item.attachmentCount, item.jobAttachments) {
                                    val stripped = MarkdownStripper.stripToSingleLine(item.text)
                                        .ifBlank { item.text.trim() }
                                    val jobSummary = when {
                                        item.jobAttachments.size == 1 -> {
                                            val j = item.jobAttachments[0]
                                            listOf(j.displayCompany, j.displayTitle)
                                                .filter { it.isNotBlank() }
                                                .joinToString(" · ")
                                        }
                                        item.jobAttachments.size > 1 -> "${item.jobAttachments.size} jobs"
                                        else -> ""
                                    }
                                    when {
                                        stripped.isNotEmpty() && jobSummary.isNotEmpty() -> "$jobSummary — $stripped"
                                        stripped.isNotEmpty() -> stripped
                                        jobSummary.isNotEmpty() -> jobSummary
                                        item.attachmentCount == 1 -> "1 attachment"
                                        item.attachmentCount > 1 -> "${item.attachmentCount} attachments"
                                        else -> "Queued message"
                                    }
                                }
                                Text(
                                    text = preview,
                                    color = colors.text,
                                    style = type.body,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (isBusy) {
                                    CircularProgressIndicator(
                                        color = colors.accent,
                                        strokeWidth = 2.dp,
                                        modifier = Modifier.size(15.dp),
                                    )
                                }
                            }

                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                QueueActionChip(
                                    label = "Steer now",
                                    icon = Icons.Rounded.Bolt,
                                    bg = colors.accentSoft,
                                    fg = colors.accent,
                                    enabled = !isBusy,
                                    onClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onSteerRun(item)
                                    },
                                )
                                QueueActionChip(
                                    label = "Edit",
                                    icon = Icons.Rounded.Edit,
                                    bg = colors.surfaceRaised,
                                    fg = colors.text,
                                    iconTint = colors.textDim,
                                    enabled = !isBusy,
                                    onClick = {
                                        if (item.source == QueuedRunSource.T3_QUEUE) {
                                            editingId = item.id
                                        } else {
                                            onEditRun(item, null)
                                        }
                                    },
                                )
                                Spacer(Modifier.weight(1f))
                                QueueActionChip(
                                    label = "Cancel",
                                    icon = Icons.Rounded.Close,
                                    bg = colors.badSoft,
                                    fg = colors.bad,
                                    enabled = !isBusy,
                                    onClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onCancelRun(item)
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QueuedInlineEditor(
    initialText: String,
    busy: Boolean,
    onCancel: () -> Unit,
    onSave: (String) -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val textFieldState = rememberTextFieldState(initialText = initialText)
    val hasText by remember(textFieldState) {
        derivedStateOf { textFieldState.text.isNotBlank() }
    }
    val canSave = !busy && hasText

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Box(
            contentAlignment = Alignment.CenterStart,
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(10.dp))
                .background(colors.bg)
                .border(0.75.dp, colors.accent.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
                .padding(horizontal = 10.dp, vertical = 8.dp),
        ) {
            BasicTextField(
                state = textFieldState,
                enabled = !busy,
                textStyle = type.body.copy(color = colors.text),
                cursorBrush = SolidColor(colors.accent),
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Sentences,
                    autoCorrectEnabled = true,
                    keyboardType = KeyboardType.Text,
                    imeAction = ImeAction.Default,
                ),
                lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 1, maxHeightInLines = 4),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .background(colors.surfaceRaised)
                .pcHoverHighlight(enabled = !busy)
                .clickable(enabled = !busy, onClick = onCancel),
        ) {
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = "Cancel edit",
                tint = colors.textDim,
                modifier = Modifier.size(16.dp),
            )
        }
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(34.dp)
                .alpha(if (canSave) 1f else 0.45f)
                .clip(CircleShape)
                .background(if (canSave) colors.accent else colors.surfaceRaised)
                .pcHoverHighlight(enabled = canSave)
                .clickable(enabled = canSave) {
                    onSave(textFieldState.text.toString().trim())
                },
        ) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = "Save queued edit",
                tint = if (canSave) colors.onAccent else colors.textFaint,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

@Composable
private fun QueueActionChip(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    bg: androidx.compose.ui.graphics.Color,
    fg: androidx.compose.ui.graphics.Color,
    iconTint: androidx.compose.ui.graphics.Color = fg,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val type = LocalPcType.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier
            .height(30.dp)
            .alpha(if (enabled) 1f else 0.5f)
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .pcHoverHighlight(enabled = enabled)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier.size(13.dp),
        )
        Text(
            text = label,
            color = fg,
            style = type.micro.copy(fontWeight = FontWeight.Medium),
        )
    }
}
