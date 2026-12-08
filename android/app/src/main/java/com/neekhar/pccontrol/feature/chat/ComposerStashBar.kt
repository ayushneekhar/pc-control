package com.neekhar.pccontrol.feature.chat

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.PcMotion
import com.neekhar.pccontrol.core.ui.pcHoverHighlight
import com.neekhar.pccontrol.core.ui.pcPressScale
import com.neekhar.pccontrol.core.ui.rememberReducedMotion

/**
 * Subtle draft stash badge & expandable tray above the composer so users can stash a longer
 * in-progress message, fire off a quick note, and restore or delete stashed drafts in 1 tap.
 */
@Composable
fun ComposerStashBar(
    stashedDrafts: List<StashedDraft>,
    onRestore: (StashedDraft) -> Unit,
    onDelete: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (stashedDrafts.isEmpty()) return
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val haptic = LocalHapticFeedback.current
    val reducedMotion = rememberReducedMotion()

    var expanded by remember(stashedDrafts.size) { mutableStateOf(false) }
    val latest = stashedDrafts.first()

    if (stashedDrafts.size == 1 && !expanded) {
        val restoreInteraction = remember { MutableInteractionSource() }
        // Ultra-compact single-stash pill bar
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = modifier
                .fillMaxWidth()
                .pcPressScale(interactionSource = restoreInteraction, pressedScale = 0.98f)
                .clip(RoundedCornerShape(14.dp))
                .background(colors.surface)
                .border(0.5.dp, colors.hairline, RoundedCornerShape(14.dp))
                .pcHoverHighlight()
                .clickable(
                    interactionSource = restoreInteraction,
                    indication = ripple(),
                ) {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onRestore(latest)
                }
                .padding(start = 12.dp, end = 6.dp, top = 7.dp, bottom = 7.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Bookmark,
                contentDescription = null,
                tint = colors.accent,
                modifier = Modifier.size(15.dp),
            )
            Text(
                text = "Stashed",
                color = colors.accent,
                style = type.micro.copy(fontWeight = FontWeight.SemiBold),
            )
            Text(
                text = latest.text.replace('\n', ' ').trim(),
                color = colors.textDim,
                style = type.caption,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
                modifier = Modifier
                    .height(26.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(colors.surfaceRaised)
                    .padding(horizontal = 8.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Restore,
                    contentDescription = null,
                    tint = colors.text,
                    modifier = Modifier.size(13.dp),
                )
                Text(
                    text = "Restore",
                    color = colors.text,
                    style = type.micro,
                )
            }
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .pcHoverHighlight()
                    .clickable { onDelete(latest.id) },
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Delete stashed draft",
                    tint = colors.textDim,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
        return
    }

    // Multi-stash collapsible card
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
                .padding(horizontal = 12.dp, vertical = 9.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Bookmark,
                contentDescription = null,
                tint = colors.accent,
                modifier = Modifier.size(15.dp),
            )
            Text(
                text = "${stashedDrafts.size} stashed drafts",
                color = colors.text,
                style = type.label.tabular().copy(fontWeight = FontWeight.Medium),
            )
            Text(
                text = "· ${latest.text.replace('\n', ' ').trim()}",
                color = colors.textFaint,
                style = type.caption,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            val arrowRotation by animateFloatAsState(
                targetValue = if (expanded) 180f else 0f,
                animationSpec = PcMotion.snappySpec(reducedMotion),
                label = "stashExpandArrowRotation",
            )
            Icon(
                imageVector = Icons.Rounded.KeyboardArrowUp,
                contentDescription = if (expanded) "Collapse stashed drafts" else "Expand stashed drafts",
                tint = colors.textDim,
                modifier = Modifier
                    .size(16.dp)
                    .graphicsLayer { rotationZ = arrowRotation },
            )
        }

        WorkLogExpandVisibility(
            visible = expanded,
            label = "composerStashExpand",
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                for (entry in stashedDrafts) {
                    HorizontalDivider(thickness = 0.5.dp, color = colors.hairline)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .pcHoverHighlight()
                            .clickable {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                expanded = false
                                onRestore(entry)
                            }
                            .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                    ) {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                text = entry.text.replace('\n', ' ').trim(),
                                color = colors.text,
                                style = type.body,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = formatStashRelativeAge(entry.createdAtMs),
                                color = colors.textFaint,
                                style = type.micro.tabular(),
                            )
                        }
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .height(28.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .background(colors.surfaceRaised)
                                .padding(horizontal = 9.dp),
                        ) {
                            Text(
                                text = "Restore",
                                color = colors.accent,
                                style = type.micro.copy(fontWeight = FontWeight.Medium),
                            )
                        }
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .pcHoverHighlight()
                                .clickable { onDelete(entry.id) },
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Delete stashed draft",
                                tint = colors.textDim,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun formatStashRelativeAge(createdAtMs: Long, nowMs: Long = System.currentTimeMillis()): String {
    val diffSec = ((nowMs - createdAtMs) / 1000L).coerceAtLeast(0L)
    return when {
        diffSec < 60L -> "Just now"
        diffSec < 3600L -> "${diffSec / 60L}m ago"
        diffSec < 86400L -> "${diffSec / 3600L}h ago"
        else -> "${diffSec / 86400L}d ago"
    }
}
