package com.neekhar.pccontrol.feature.watch.voice

import android.text.format.DateFormat
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.ChatBubble
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.PcColors
import com.neekhar.pccontrol.core.theme.TabularNumStyle
import com.neekhar.pccontrol.core.ui.PcBottomSheet
import com.neekhar.pccontrol.core.ui.PcMotion
import com.neekhar.pccontrol.core.ui.pcPointerHand
import com.neekhar.pccontrol.core.ui.pcPressScale
import com.neekhar.pccontrol.core.ui.rememberReducedMotion

/**
 * Subtle Room Chat action button matching [SyncPlaySubtleActionButton] (36dp height, radius 12dp),
 * displaying a compact mint unread badge when partner messages arrive while chat is closed.
 */
@Composable
fun RoomChatActionButton(
    unreadCount: Int,
    connected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    label: String = "Chat",
) {
    val colors = LocalPcColors.current
    val interaction = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = modifier
            .height(36.dp)
            .pcPressScale(interactionSource = interaction, pressedScale = 0.96f)
            .clip(shape)
            .background(colors.surfaceRaised)
            .pcPointerHand()
            .clickable(
                role = Role.Button,
                interactionSource = interaction,
                indication = ripple(),
                onClick = onClick,
            )
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
    ) {
        Icon(
            imageVector = Icons.Rounded.ChatBubble,
            contentDescription = null,
            tint = when {
                unreadCount > 0 -> colors.accent
                connected -> colors.textDim
                else -> colors.textFaint
            },
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = label,
            color = colors.text,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (unreadCount > 0) {
            Box(
                modifier = Modifier
                    .defaultMinSize(minWidth = 18.dp, minHeight = 18.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(colors.accent)
                    .padding(horizontal = 5.dp, vertical = 1.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (unreadCount > 99) "99+" else unreadCount.toString(),
                    color = colors.onAccent,
                    style = TabularNumStyle.copy(
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    maxLines = 1,
                )
            }
        }
    }
}

/**
 * Subtle transient toast/preview pill shown when a partner sends a chat message or reaction
 * while the Room Chat sheet is closed. Tapping opens Room Chat immediately.
 */
@Composable
fun RoomChatPreviewPill(
    preview: RoomChatPreview,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    colors: PcColors = LocalPcColors.current,
) {
    val interaction = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(999.dp)
    Row(
        modifier = modifier
            .widthIn(max = 340.dp)
            .pcPressScale(interactionSource = interaction, pressedScale = 0.97f)
            .clip(shape)
            .background(colors.surface.copy(alpha = 0.96f))
            .border(0.75.dp, colors.hairline, shape)
            .pcPointerHand()
            .clickable(
                role = Role.Button,
                interactionSource = interaction,
                indication = ripple(),
                onClick = onClick,
            )
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (preview.isReaction && !preview.emoji.isNullOrBlank()) {
            Text(
                text = preview.emoji,
                fontSize = 16.sp,
                maxLines = 1,
            )
            Text(
                text = "${preview.senderName} reacted",
                color = colors.text,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        } else {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(colors.accent),
            )
            Text(
                text = preview.senderName,
                color = colors.text,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
            Text(
                text = preview.text,
                color = colors.textDim,
                fontSize = 13.sp,
                fontWeight = FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
    }
}

/**
 * Restrained dark bottom sheet / desktop dialog for Watch Together Room Chat & quick reactions.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RoomChatBottomSheet(
    state: RoomChatUiState,
    onSendMessage: (String) -> Boolean,
    onSendReaction: (RoomReactionId) -> Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val reducedMotion = rememberReducedMotion()
    val dotColor by animateColorAsState(
        targetValue = when (state.status) {
            RoomChannelStatus.CONNECTED -> colors.accent
            RoomChannelStatus.RECONNECTING -> colors.warn
            RoomChannelStatus.CONNECTING, RoomChannelStatus.IDLE -> colors.textFaint
        },
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
        label = "roomChatStatusDot",
    )
    val subtitle = when (state.status) {
        RoomChannelStatus.CONNECTED -> state.roomName?.takeIf { it.isNotBlank() } ?: "Connected"
        RoomChannelStatus.CONNECTING -> "Connecting…"
        RoomChannelStatus.RECONNECTING -> "Reconnecting…"
        RoomChannelStatus.IDLE -> "Disconnected"
    }

    PcBottomSheet(
        onDismissRequest = onDismiss,
        modifier = modifier,
        desktopMaxWidth = 460.dp,
        containerColor = colors.surface,
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 12.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "Room chat",
                        color = colors.text,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(dotColor),
                        )
                        Text(
                            text = subtitle,
                            color = colors.textDim,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Normal,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(colors.surfaceRaised)
                        .pcPointerHand()
                        .clickable(role = Role.Button, onClick = onDismiss),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Close room chat",
                        tint = colors.textDim,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            HorizontalDivider(thickness = 0.75.dp, color = colors.hairline)

            RoomChatPanelContent(
                state = state,
                onSendMessage = onSendMessage,
                onSendReaction = onSendReaction,
                colors = colors,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 240.dp, max = 430.dp),
            )
        }
    }
}

/**
 * Reusable core Room Chat UI (scrollable message list, quick reaction row, text input + send)
 * shared between [RoomChatBottomSheet] on Watch Remote and `PlayerSelectionOverlay` on Watch Player.
 */
@Composable
fun RoomChatPanelContent(
    state: RoomChatUiState,
    onSendMessage: (String) -> Boolean,
    onSendReaction: (RoomReactionId) -> Boolean,
    modifier: Modifier = Modifier,
    colors: PcColors = LocalPcColors.current,
) {
    val context = LocalContext.current
    val is24Hour = remember(context) { DateFormat.is24HourFormat(context) }
    val listState = rememberLazyListState()
    var draft by rememberSaveable(state.roomId) { mutableStateOf("") }

    LaunchedEffect(state.entries.size) {
        if (state.entries.isNotEmpty()) {
            listState.animateScrollToItem(state.entries.lastIndex)
        }
    }

    val normalizedDraft = remember(draft) { RoomChatProtocol.normalizeChatText(draft) }
    val canSend = state.isConnected && normalizedDraft != null

    val submitDraft: () -> Unit = {
        if (canSend && onSendMessage(draft)) {
            draft = ""
        }
    }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (!state.error.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(colors.badSoft)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(
                    text = state.error,
                    color = colors.bad,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // Scrollable message & reaction feed
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            if (state.entries.isEmpty()) {
                Column(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(horizontal = 24.dp, vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ChatBubbleOutline,
                        contentDescription = null,
                        tint = colors.textFaint,
                        modifier = Modifier.size(28.dp),
                    )
                    Text(
                        text = "No messages yet",
                        color = colors.text,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "Send a note or tap a quick reaction below.",
                        color = colors.textDim,
                        fontSize = 12.5.sp,
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(
                        items = state.entries,
                        key = { it.key },
                    ) { entry ->
                        when (entry) {
                            is RoomChatEntry.Message -> RoomChatMessageBubble(
                                entry = entry,
                                is24Hour = is24Hour,
                                colors = colors,
                            )
                            is RoomChatEntry.Reaction -> RoomChatReactionRow(
                                entry = entry,
                                is24Hour = is24Hour,
                                colors = colors,
                            )
                        }
                    }
                }
            }
        }

        // Quick reaction row (same 5 emoji presets as Watch Together desktop & mpv HUD)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RoomReactionId.entries.forEach { reaction ->
                val interaction = remember { MutableInteractionSource() }
                val pillShape = RoundedCornerShape(999.dp)
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(36.dp)
                        .pcPressScale(interactionSource = interaction, pressedScale = 0.92f)
                        .clip(pillShape)
                        .background(colors.surfaceRaised)
                        .pcPointerHand()
                        .clickable(
                            enabled = state.isConnected,
                            role = Role.Button,
                            interactionSource = interaction,
                            indication = ripple(),
                            onClick = { onSendReaction(reaction) },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = reaction.emoji,
                        fontSize = 17.sp,
                        maxLines = 1,
                    )
                }
            }
        }

        // Composer input + send button
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val inputShape = RoundedCornerShape(12.dp)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .defaultMinSize(minHeight = 42.dp)
                    .clip(inputShape)
                    .background(colors.surfaceRaised)
                    .border(0.75.dp, colors.hairline, inputShape)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                BasicTextField(
                    value = draft,
                    onValueChange = { next ->
                        if (next.codePointCount(0, next.length) <= RoomChatProtocol.ROOM_CHAT_MAX_CHARS) {
                            draft = next
                        }
                    },
                    enabled = state.isConnected,
                    maxLines = 3,
                    textStyle = TextStyle(
                        color = colors.text,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Normal,
                    ),
                    cursorBrush = SolidColor(colors.accent),
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Sentences,
                        imeAction = ImeAction.Send,
                    ),
                    keyboardActions = KeyboardActions(
                        onSend = { submitDraft() },
                    ),
                    decorationBox = { innerTextField ->
                        Box(modifier = Modifier.fillMaxWidth()) {
                            if (draft.isEmpty()) {
                                Text(
                                    text = if (state.isConnected) "Message room…" else "Connecting to room…",
                                    color = colors.textFaint,
                                    fontSize = 14.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            innerTextField()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            val sendInteraction = remember { MutableInteractionSource() }
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .pcPressScale(interactionSource = sendInteraction, pressedScale = 0.92f)
                    .clip(CircleShape)
                    .background(if (canSend) colors.accent else colors.surfaceRaised)
                    .pcPointerHand()
                    .clickable(
                        enabled = canSend,
                        role = Role.Button,
                        interactionSource = sendInteraction,
                        indication = ripple(),
                        onClick = submitDraft,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.Send,
                    contentDescription = "Send message",
                    tint = if (canSend) colors.onAccent else colors.textFaint,
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        val charCount = draft.codePointCount(0, draft.length)
        if (charCount >= 420) {
            Text(
                text = "$charCount/${RoomChatProtocol.ROOM_CHAT_MAX_CHARS}",
                color = if (charCount >= RoomChatProtocol.ROOM_CHAT_MAX_CHARS) colors.warn else colors.textFaint,
                style = TabularNumStyle.copy(fontSize = 11.sp),
                modifier = Modifier.align(Alignment.End),
            )
        }
    }
}

@Composable
private fun RoomChatMessageBubble(
    entry: RoomChatEntry.Message,
    is24Hour: Boolean,
    colors: PcColors,
) {
    val timeText = remember(entry.sentAt, is24Hour) {
        RoomChatProtocol.formatChatTime(entry.sentAt, is24Hour = is24Hour)
    }
    val alignment = if (entry.fromSelf) Alignment.End else Alignment.Start
    val bubbleShape = if (entry.fromSelf) {
        RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp, bottomStart = 14.dp, bottomEnd = 4.dp)
    } else {
        RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp, bottomStart = 4.dp, bottomEnd = 14.dp)
    }
    val bubbleBg = if (entry.fromSelf) colors.accentSoft else colors.surfaceRaised
    val statusText = when {
        !entry.fromSelf -> timeText
        entry.status == RoomChatDeliveryStatus.SENDING -> "Sending…"
        entry.status == RoomChatDeliveryStatus.FAILED -> "Failed"
        else -> timeText
    }
    val statusColor = when {
        entry.fromSelf && entry.status == RoomChatDeliveryStatus.FAILED -> colors.bad
        else -> colors.textFaint
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = alignment,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        if (!entry.fromSelf) {
            Text(
                text = entry.userName,
                color = colors.textDim,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(start = 4.dp),
            )
        }
        Column(
            modifier = Modifier
                .widthIn(max = 280.dp)
                .clip(bubbleShape)
                .background(bubbleBg)
                .then(
                    if (entry.fromSelf) {
                        Modifier.border(0.75.dp, colors.accent.copy(alpha = 0.28f), bubbleShape)
                    } else {
                        Modifier
                    },
                )
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = entry.text,
                color = colors.text,
                fontSize = 14.sp,
                fontWeight = FontWeight.Normal,
                lineHeight = 19.sp,
            )
            if (statusText.isNotEmpty()) {
                Text(
                    text = statusText,
                    color = statusColor,
                    style = TabularNumStyle.copy(fontSize = 10.5.sp),
                    modifier = Modifier.align(Alignment.End),
                )
            }
        }
    }
}

@Composable
private fun RoomChatReactionRow(
    entry: RoomChatEntry.Reaction,
    is24Hour: Boolean,
    colors: PcColors,
) {
    val timeText = remember(entry.sentAt, is24Hour) {
        RoomChatProtocol.formatChatTime(entry.sentAt, is24Hour = is24Hour)
    }
    val who = if (entry.fromSelf) "You" else entry.userName
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(colors.surfaceRaised)
                .padding(horizontal = 11.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = entry.emoji,
                fontSize = 14.sp,
                maxLines = 1,
            )
            Text(
                text = "$who reacted",
                color = colors.textDim,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
            if (timeText.isNotEmpty()) {
                Spacer(modifier = Modifier.size(1.dp))
                Text(
                    text = timeText,
                    color = colors.textFaint,
                    style = TabularNumStyle.copy(fontSize = 11.sp),
                    maxLines = 1,
                )
            }
        }
    }
}
