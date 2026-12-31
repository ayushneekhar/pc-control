package com.neekhar.pccontrol.feature.chat

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.ui.PcMotion
import com.neekhar.pccontrol.core.ui.rememberReducedMotion

/**
 * The quick reactions row shown at the top of a message's actions. An active emoji sits on the
 * accent-soft circle; tapping it again removes it.
 */
@Composable
internal fun ChatReactionBar(
    active: List<String>,
    onPick: (String) -> Unit,
    modifier: Modifier = Modifier,
    trackColor: Color = LocalPcColors.current.surfaceRaised,
) {
    Row(
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(999.dp))
            .background(trackColor)
            .padding(horizontal = 6.dp, vertical = 4.dp),
    ) {
        for (emoji in ChatLogic.QUICK_REACTIONS) {
            ReactionChoice(emoji = emoji, selected = emoji in active, onClick = { onPick(emoji) })
        }
    }
}

@Composable
private fun ReactionChoice(emoji: String, selected: Boolean, onClick: () -> Unit) {
    val colors = LocalPcColors.current
    val haptic = LocalHapticFeedback.current
    val reducedMotion = rememberReducedMotion()
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && !reducedMotion) 1.22f else 1f,
        animationSpec = PcMotion.springSnappy(),
        label = "reactionPress",
    )
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(44.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(CircleShape)
            .background(if (selected) colors.accentSoft else Color.Transparent)
            .semantics {
                contentDescription = if (selected) "Remove $emoji reaction" else "React with $emoji"
                this.selected = selected
            }
            .clickable(interactionSource = interaction, indication = null, role = Role.Button) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            },
    ) {
        Text(text = emoji, fontSize = 24.sp)
    }
}

/**
 * Compact reactions attached to a message's bottom corner. A ring in the screen colour cuts it
 * out of the bubble it overlaps.
 */
@Composable
internal fun ChatReactionPill(
    reactions: List<String>,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    if (reactions.isEmpty()) return
    val colors = LocalPcColors.current
    Row(
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .height(26.dp)
            .clip(RoundedCornerShape(999.dp))
            .border(2.dp, colors.bg, RoundedCornerShape(999.dp))
            .background(colors.surfaceRaised)
            .semantics(mergeDescendants = true) {
                contentDescription = "Reactions: ${reactions.joinToString(" ")}"
            }
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(horizontal = 8.dp),
    ) {
        for (emoji in reactions) {
            Text(text = emoji, fontSize = 13.sp)
        }
    }
}

/** Pull the element up over the one above it by [overlap] without leaving a gap below. */
internal fun Modifier.overlapAbove(overlap: Dp): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    val shift = overlap.roundToPx().coerceAtMost(placeable.height)
    layout(placeable.width, placeable.height - shift) {
        placeable.place(0, -shift)
    }
}
