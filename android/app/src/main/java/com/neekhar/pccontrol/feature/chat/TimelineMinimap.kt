package com.neekhar.pccontrol.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FormatListNumbered
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.PcBottomSheet
import com.neekhar.pccontrol.core.ui.pcHoverHighlight

@Immutable
data class TurnJumpItem(
    val turnNumber: Int,
    val messageId: String,
    val listIndex: Int,
    val preview: String,
    val createdAt: Double,
)

/**
 * Compact header button showing the number of user turns in the loaded conversation.
 * Tapping opens [TimelineMinimapSheet] to jump directly to any prompt.
 */
@Composable
fun TimelineMinimapPill(
    turnCount: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (turnCount < 2) return
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .background(colors.surfaceRaised.copy(alpha = 0.92f))
            .border(0.5.dp, colors.hairline, RoundedCornerShape(999.dp))
            .pcHoverHighlight()
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 6.dp),
    ) {
        Icon(
            imageVector = Icons.Rounded.FormatListNumbered,
            contentDescription = "Jump to turn",
            tint = colors.textDim,
            modifier = Modifier.size(14.dp),
        )
        Text(
            text = "$turnCount",
            color = colors.textDim,
            style = type.caption.tabular().copy(fontWeight = FontWeight.Medium),
        )
    }
}

/**
 * Native bottom sheet listing all user turns in the loaded conversation for instant jump navigation.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TimelineMinimapSheet(
    turns: List<TurnJumpItem>,
    currentVisibleListIndex: Int,
    onJumpToTurn: (TurnJumpItem) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current

    // Highlight the latest turn whose index is <= the first visible list item (or closest).
    val activeTurnId = remember(turns, currentVisibleListIndex) {
        turns.lastOrNull { it.listIndex <= currentVisibleListIndex }?.messageId
            ?: turns.firstOrNull()?.messageId
    }

    PcBottomSheet(
        onDismissRequest = onDismiss,
        contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 6.dp, bottom = 18.dp),
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "Jump to turn",
                    color = colors.text,
                    style = type.cardTitle.copy(fontSize = 17.sp, fontWeight = FontWeight.SemiBold),
                )
                Text(
                    text = "${turns.size} ${if (turns.size == 1) "prompt" else "prompts"}",
                    color = colors.textFaint,
                    style = type.caption.tabular(),
                )
            }

            HorizontalDivider(color = colors.hairline, thickness = 0.5.dp)

            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp),
            ) {
                items(
                    items = turns.reversed(),
                    key = { it.messageId },
                ) { turn ->
                    val isCurrent = turn.messageId == activeTurnId
                    val timeLabel = remember(turn.createdAt) { ChatLogic.formatChatTime(turn.createdAt) }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (isCurrent) colors.surfaceRaised else colors.surface)
                            .pcHoverHighlight()
                            .clickable {
                                onJumpToTurn(turn)
                                onDismiss()
                            }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .widthIn(min = 24.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .background(if (isCurrent) colors.accentSoft else colors.surfaceRaised)
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = "${turn.turnNumber}",
                                color = if (isCurrent) colors.accent else colors.textFaint,
                                style = type.micro.tabular().copy(fontWeight = FontWeight.SemiBold),
                            )
                        }
                        Text(
                            text = turn.preview.ifBlank { "(attachment)" },
                            color = if (isCurrent) colors.text else colors.textDim,
                            style = type.body.copy(
                                fontSize = 14.sp,
                                fontWeight = if (isCurrent) FontWeight.Medium else FontWeight.Normal,
                            ),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (timeLabel.isNotEmpty()) {
                            Text(
                                text = timeLabel,
                                color = colors.textFaint,
                                style = type.micro.tabular(),
                                maxLines = 1,
                            )
                        }
                        if (isCurrent) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(colors.accent),
                            )
                        }
                    }
                }
            }
        }
    }
}
