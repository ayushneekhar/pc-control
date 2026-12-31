package com.neekhar.pccontrol.feature.chat

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.BrokenImage
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.FolderZip
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Reply
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.neekhar.pccontrol.R
import com.neekhar.pccontrol.core.platform.MarkdownStripper
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.MonoTextStyle
import com.neekhar.pccontrol.core.theme.PcMonoFontFamily
import com.neekhar.pccontrol.core.theme.TabularNumStyle
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.PcAnimatedVisibility
import com.neekhar.pccontrol.core.ui.PcMotion
import com.neekhar.pccontrol.core.ui.pcHorizontalWheelScroll
import com.neekhar.pccontrol.core.ui.pcHoverHighlight
import com.neekhar.pccontrol.core.ui.pcPointerHand
import com.neekhar.pccontrol.core.ui.pcPressScale
import com.neekhar.pccontrol.core.ui.rememberReducedMotion
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private val UserBubbleStandaloneShape = RoundedCornerShape(
    topStart = ChatMessageGrouping.OUTER_CORNER_DP.dp,
    topEnd = ChatMessageGrouping.OUTER_CORNER_DP.dp,
    bottomStart = ChatMessageGrouping.OUTER_CORNER_DP.dp,
    bottomEnd = ChatMessageGrouping.TAIL_CORNER_DP.dp,
)

private val UserBubbleFirstShape = RoundedCornerShape(
    topStart = ChatMessageGrouping.OUTER_CORNER_DP.dp,
    topEnd = ChatMessageGrouping.OUTER_CORNER_DP.dp,
    bottomStart = ChatMessageGrouping.OUTER_CORNER_DP.dp,
    bottomEnd = ChatMessageGrouping.GROUPED_INNER_CORNER_DP.dp,
)

private val UserBubbleMiddleShape = RoundedCornerShape(
    topStart = ChatMessageGrouping.OUTER_CORNER_DP.dp,
    topEnd = ChatMessageGrouping.GROUPED_INNER_CORNER_DP.dp,
    bottomStart = ChatMessageGrouping.OUTER_CORNER_DP.dp,
    bottomEnd = ChatMessageGrouping.GROUPED_INNER_CORNER_DP.dp,
)

private val UserBubbleLastShape = RoundedCornerShape(
    topStart = ChatMessageGrouping.OUTER_CORNER_DP.dp,
    topEnd = ChatMessageGrouping.GROUPED_INNER_CORNER_DP.dp,
    bottomStart = ChatMessageGrouping.OUTER_CORNER_DP.dp,
    bottomEnd = ChatMessageGrouping.TAIL_CORNER_DP.dp,
)

private fun userBubbleShapeFor(
    groupedWithPrevious: Boolean,
    groupedWithNext: Boolean,
): RoundedCornerShape = when {
    groupedWithPrevious && groupedWithNext -> UserBubbleMiddleShape
    groupedWithPrevious -> UserBubbleLastShape
    groupedWithNext -> UserBubbleFirstShape
    else -> UserBubbleStandaloneShape
}

private val BlockquoteShape = RoundedCornerShape(
    topStart = 3.dp,
    bottomStart = 3.dp,
    topEnd = 8.dp,
    bottomEnd = 8.dp,
)

private val CodeCardShape = RoundedCornerShape(12.dp)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ChatMessageItem(
    msg: ChatMessage,
    canRetry: Boolean,
    isQueued: Boolean,
    canSteer: Boolean,
    linkPreview: LinkPreview?,
    resolveAttachmentSource: (String) -> ChatAttachmentSource,
    onRequestLinkPreview: (String) -> Unit,
    onOpenUrl: (String) -> Unit,
    onLongPress: (ChatMessage) -> Unit,
    onReply: (ChatMessage) -> Unit,
    onCopyCode: (String) -> Unit,
    onRetry: (ChatMessage) -> Unit,
    onSteer: (ChatMessage) -> Unit,
    onPressReplyQuote: (String) -> Unit,
    onPressImage: (PreviewImageItem) -> Unit,
    onOpenJob: ((ChatJobAttachment) -> Unit)? = null,
    onToggleActivityExpand: ((Boolean) -> Unit)? = null,
    onStreamingRevealGrow: (() -> Unit)? = null,
    t3ThreadPeeks: Map<String, T3ThreadPeekResponse?> = emptyMap(),
    onRequestT3ThreadPeek: (String) -> Unit = {},
    onPeekT3Thread: ((T3ThreadPeekTarget) -> Unit)? = null,
    onNotify: (String) -> Unit = {},
    isLatestAssistant: Boolean = false,
    onApprovePlan: (() -> Unit)? = null,
    onPlanFeedback: ((ChatMessage) -> Unit)? = null,
    searchQuery: String = "",
    isActiveSearchMatch: Boolean = false,
    showStreamingCursor: Boolean = msg.isStreaming,
    activityPhase: ChatActivityPhase = ChatActivityPhase.IDLE,
    busyKind: String? = null,
    busyReason: String? = null,
    busySince: Double? = null,
    backgroundTasks: List<ChatBackgroundTask> = emptyList(),
    precomputedPreviewUrl: String? = null,
    hasPrecomputedPreviewUrl: Boolean = false,
    precomputedT3Links: List<Pair<String, String>>? = null,
    activeBackgroundThreadIds: Set<String> = emptySet(),
    animateEntrance: Boolean = false,
    highlightTrigger: Int = 0,
    groupedWithPrevious: Boolean = false,
    groupedWithNext: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val reducedMotion = rememberReducedMotion()

    val highlightFlashAlpha = remember(msg.id) { Animatable(0f) }
    LaunchedEffect(highlightTrigger, reducedMotion) {
        if (highlightTrigger > 0) {
            if (reducedMotion) {
                highlightFlashAlpha.snapTo(1f)
                delay(ChatMotionDefaults.JUMP_HIGHLIGHT_REDUCED_HOLD_MS)
                highlightFlashAlpha.snapTo(0f)
            } else {
                highlightFlashAlpha.snapTo(1f)
                highlightFlashAlpha.animateTo(
                    targetValue = 0f,
                    animationSpec = tween(
                        durationMillis = ChatMotionDefaults.JUMP_HIGHLIGHT_DURATION_MS,
                        easing = PcMotion.EaseOut,
                    ),
                )
            }
        }
    }

    if (msg.isSystem) {
        SystemBoundaryRow(text = msg.text, modifier = modifier)
        return
    }

    if (!msg.isUser && msg.isPending) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .padding(vertical = 2.dp),
        ) {
            if (activityPhase == ChatActivityPhase.BACKGROUND) {
                BackgroundWorkCard(
                    tasks = backgroundTasks,
                    busySince = busySince,
                    onPeekT3Thread = onPeekT3Thread,
                )
            } else {
                LiveStreamingActivityCard(
                    progress = msg.progress,
                    busyKind = busyKind,
                    busyReason = busyReason,
                    busySince = busySince,
                    backgroundTasks = backgroundTasks,
                    onPeekT3Thread = onPeekT3Thread,
                    onToggleExpand = onToggleActivityExpand,
                    onCopyCommand = onCopyCode,
                )
            }
        }
        return
    }

    val previewUrl = remember(msg.role, msg.status, msg.text, hasPrecomputedPreviewUrl, precomputedPreviewUrl) {
        if (hasPrecomputedPreviewUrl) {
            precomputedPreviewUrl
        } else if (!msg.isSystem && !msg.isPending && !msg.isStreaming && !msg.isError) {
            ChatMarkdownCache.previewUrl(msg.text)
        } else {
            null
        }
    }
    val t3Links = remember(msg.role, msg.status, msg.text, precomputedT3Links, activeBackgroundThreadIds) {
        val links = if (precomputedT3Links != null) {
            precomputedT3Links
        } else if (!msg.isSystem && !msg.isPending && !msg.isStreaming && !msg.isError) {
            ChatMarkdownCache.t3ThreadLinks(msg.text)
        } else {
            emptyList()
        }
        ChatLogic.t3LinksWithoutActiveBackground(links, activeBackgroundThreadIds)
    }

    LaunchedEffect(previewUrl) {
        if (previewUrl != null && !ChatLogic.isT3ThreadWebUrl(previewUrl)) {
            onRequestLinkPreview(previewUrl)
        }
    }

    val replyRef = remember(msg.replyTo) { msg.replyRef() }
    val attachments = msg.attachments.orEmpty()
    val jobAttachments = msg.jobAttachments.orEmpty()
    val hasText = msg.text.isNotBlank()
    val canOpenActions = msg.canOpenActions
    val canSwipeReply = remember(msg) { !msg.isStreaming && ChatLogic.isReplyableMessage(msg) }

    val triggerLongPress: (() -> Unit)? = remember(canOpenActions, msg, onLongPress) {
        if (canOpenActions) {
            { onLongPress(msg) }
        } else {
            null
        }
    }
    val onSwipeReply = remember(msg, onReply) { { onReply(msg) } }

    if (msg.isUser) {
        val queuedBg = colors.surface
        val queuedBorder = colors.textFaint.copy(alpha = 0.55f)
        val itemKey = remember(msg.id, msg.clientId) { ChatLogic.getChatMessageKey(msg) }
        val playEntrance = remember(itemKey) { animateEntrance && !reducedMotion }
        val entranceProgress = remember(itemKey) { Animatable(if (playEntrance) 0f else 1f) }
        LaunchedEffect(itemKey, playEntrance, reducedMotion) {
            if (playEntrance && !reducedMotion) {
                entranceProgress.animateTo(
                    targetValue = 1f,
                    animationSpec = PcMotion.springGentle(),
                )
            } else if (entranceProgress.value != 1f) {
                entranceProgress.snapTo(1f)
            }
        }
        val entranceModifier = if (playEntrance) {
            Modifier.graphicsLayer {
                val p = entranceProgress.value
                alpha = (p * 1.25f).coerceIn(0f, 1f)
                translationY = (1f - p) * ChatMotionDefaults.MESSAGE_ENTRANCE_SLIDE_DP.dp.toPx()
            }
        } else {
            Modifier
        }
        val accentFlashColor = colors.accent

        SwipeableMessageRow(
            enabled = canSwipeReply,
            onSwipeReply = onSwipeReply,
            modifier = modifier.then(entranceModifier),
        ) {
            Column(
                horizontalAlignment = Alignment.End,
                modifier = Modifier.fillMaxWidth(),
            ) {
                BoxWithConstraints(
                    contentAlignment = Alignment.CenterEnd,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    val bubbleMaxWidth = maxWidth * 0.82f
                    val hasImageAttachments = attachments.any { it.isImage || it.isVideo }
                    val bubbleShape = userBubbleShapeFor(
                        groupedWithPrevious = groupedWithPrevious,
                        groupedWithNext = groupedWithNext,
                    )
                    Column(
                        verticalArrangement = Arrangement.spacedBy(if (hasImageAttachments) 8.dp else 6.dp),
                        modifier = Modifier
                            .widthIn(min = 44.dp, max = bubbleMaxWidth)
                            .clip(bubbleShape)
                            .background(if (isQueued) queuedBg else colors.surfaceRaised)
                            .drawBehind {
                                val flash = highlightFlashAlpha.value
                                if (flash > 0.005f) {
                                    val outline = bubbleShape.createOutline(size, layoutDirection, this)
                                    drawOutline(
                                        outline = outline,
                                        color = accentFlashColor.copy(alpha = 0.20f * flash),
                                    )
                                }
                            }
                            .drawWithContent {
                                drawContent()
                                val flash = highlightFlashAlpha.value
                                if (flash > 0.005f) {
                                    val outline = bubbleShape.createOutline(size, layoutDirection, this)
                                    drawOutline(
                                        outline = outline,
                                        color = accentFlashColor.copy(alpha = 0.85f * flash),
                                        style = Stroke(width = 1.5.dp.toPx()),
                                    )
                                }
                            }
                            .then(
                                if (isQueued) {
                                    Modifier.drawBehind {
                                        val strokeWidth = 1.dp.toPx()
                                        val dash = 4.dp.toPx()
                                        val outline = bubbleShape.createOutline(size, layoutDirection, this)
                                        drawOutline(
                                            outline = outline,
                                            color = queuedBorder,
                                            style = Stroke(
                                                width = strokeWidth,
                                                pathEffect = PathEffect.dashPathEffect(floatArrayOf(dash, dash), 0f),
                                            ),
                                        )
                                    }
                                } else if (isActiveSearchMatch) {
                                    Modifier.border(1.dp, colors.accent.copy(alpha = 0.7f), bubbleShape)
                                } else {
                                    Modifier
                                }
                            )
                            .combinedClickable(
                                onClick = {},
                                onLongClick = triggerLongPress,
                            )
                            .padding(if (hasImageAttachments) 8.dp else 12.dp),
                    ) {
                        if (replyRef != null) {
                            ReplyQuoteBlock(
                                replyRef = replyRef,
                                isUser = true,
                                onClick = { onPressReplyQuote(replyRef.id) },
                            )
                        }
                        if (attachments.isNotEmpty()) {
                            MessageAttachmentGrid(
                                attachments = attachments,
                                isUser = true,
                                resolveAttachmentSource = resolveAttachmentSource,
                                onPressImage = onPressImage,
                                onLongPress = triggerLongPress,
                            )
                        }
                        if (jobAttachments.isNotEmpty()) {
                            MessageJobAttachmentsList(
                                jobs = jobAttachments,
                                isUser = true,
                                onOpenJob = onOpenJob,
                                onLongPress = triggerLongPress,
                            )
                        }
                        if (hasText) {
                            Column(
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = if (hasImageAttachments) {
                                    Modifier.padding(start = 4.dp, end = 4.dp, bottom = 2.dp)
                                } else {
                                    Modifier
                                },
                            ) {
                                MarkdownMessageBody(
                                    text = msg.text,
                                    isUser = true,
                                    muted = isQueued,
                                    resolveAttachmentSource = resolveAttachmentSource,
                                    onOpenUrl = onOpenUrl,
                                    onCopyCode = onCopyCode,
                                    onPressImage = onPressImage,
                                    onLongPress = triggerLongPress,
                                    onNotify = onNotify,
                                    searchQuery = searchQuery,
                                    isActiveSearchMatch = isActiveSearchMatch,
                                )
                                if (previewUrl != null && !ChatLogic.isT3ThreadWebUrl(previewUrl)) {
                                    linkPreview?.let { preview ->
                                        LinkPreviewCard(
                                            preview = preview,
                                            fallbackUrl = previewUrl,
                                            isUser = true,
                                            onOpenUrl = onOpenUrl,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (msg.reactions.isNotEmpty()) {
                    ChatReactionPill(
                        reactions = msg.reactions,
                        onClick = triggerLongPress,
                        modifier = Modifier
                            .overlapAbove(8.dp)
                            .padding(end = 10.dp),
                    )
                }

                if (isQueued) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(top = 4.dp, end = 4.dp),
                    ) {
                        Text(
                            text = "Queued",
                            color = colors.textFaint,
                            style = type.caption,
                        )
                        if (canSteer) {
                            Text(
                                text = "·",
                                color = colors.textFaint,
                                style = type.caption,
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .pcHoverHighlight()
                                    .clickable { onSteer(msg) }
                                    .padding(horizontal = 4.dp, vertical = 2.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Bolt,
                                    contentDescription = null,
                                    tint = colors.accent,
                                    modifier = Modifier.size(13.dp),
                                )
                                Text(
                                    text = "Send now",
                                    color = colors.accent,
                                    style = type.caption.copy(fontWeight = FontWeight.Medium),
                                )
                            }
                        }
                    }
                }
            }
        }
        return
    }

    // Bubbleless Assistant Reply
    val hasCompletedProgress = remember(msg.progress) {
        ChatLogic.formatProgressSummary(msg.progress) != null
    }
    val accentFlashColor = colors.accent

    Column(
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = modifier
            .fillMaxWidth()
            .drawBehind {
                val flash = highlightFlashAlpha.value
                if (flash > 0.005f) {
                    val radius = CornerRadius(12.dp.toPx(), 12.dp.toPx())
                    val insetX = if (isActiveSearchMatch) 0f else -6.dp.toPx()
                    val insetY = if (isActiveSearchMatch) 0f else -4.dp.toPx()
                    val topLeft = Offset(insetX, insetY)
                    val rectSize = Size(size.width - insetX * 2f, size.height - insetY * 2f)
                    drawRoundRect(
                        color = accentFlashColor.copy(alpha = 0.14f * flash),
                        topLeft = topLeft,
                        size = rectSize,
                        cornerRadius = radius,
                    )
                    drawRoundRect(
                        color = accentFlashColor.copy(alpha = 0.80f * flash),
                        topLeft = topLeft,
                        size = rectSize,
                        cornerRadius = radius,
                        style = Stroke(width = 1.25.dp.toPx()),
                    )
                }
            }
            .then(
                if (isActiveSearchMatch) {
                    Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.surface.copy(alpha = 0.6f))
                        .border(0.75.dp, colors.accent.copy(alpha = 0.55f), RoundedCornerShape(12.dp))
                        .padding(horizontal = 10.dp, vertical = 8.dp)
                } else {
                    Modifier.padding(vertical = 2.dp)
                },
            ),
    ) {
        if (!msg.isStreaming && hasCompletedProgress && msg.progress != null) {
            CompletedProgressBlock(
                messageId = msg.id,
                progress = msg.progress,
                onCopyCommand = onCopyCode,
            )
        } else if (msg.isStreaming && msg.progress != null && msg.progress.steps.isNotEmpty()) {
            CompletedProgressBlock(
                messageId = msg.id,
                progress = msg.progress,
                onCopyCommand = onCopyCode,
            )
        }

        SwipeableMessageRow(
            enabled = canSwipeReply,
            onSwipeReply = onSwipeReply,
        ) {
            if (msg.isError) {
                val errDisplay = msg.error?.takeIf { it.isNotBlank() } ?: "Request failed"
                val errAnnotated = remember(errDisplay, searchQuery, isActiveSearchMatch, colors.bad, colors.accent, colors.onAccent) {
                    applySearchHighlight(
                        source = AnnotatedString(errDisplay),
                        query = searchQuery,
                        highlightBg = if (isActiveSearchMatch) colors.accent else colors.accent.copy(alpha = 0.28f),
                        highlightFg = if (isActiveSearchMatch) colors.onAccent else colors.text,
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Min)
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.badSoft)
                        .border(0.5.dp, colors.hairline, RoundedCornerShape(12.dp))
                        .combinedClickable(
                            onClick = {},
                            onLongClick = triggerLongPress,
                        ),
                ) {
                    Box(
                        modifier = Modifier
                            .width(3.dp)
                            .fillMaxHeight()
                            .background(colors.bad),
                    )
                    Column(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Text(
                            text = errAnnotated,
                            color = colors.bad,
                            fontSize = 14.sp,
                            lineHeight = 20.sp,
                        )
                        if (canRetry) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(colors.surface)
                                    .border(0.5.dp, colors.hairline, RoundedCornerShape(999.dp))
                                    .pcHoverHighlight()
                                    .clickable { onRetry(msg) }
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = "Retry",
                                    tint = colors.bad,
                                    modifier = Modifier.size(14.dp),
                                )
                                Text(
                                    text = "Retry",
                                    color = colors.bad,
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                    }
                }
            } else {
                Column(
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .combinedClickable(
                            onClick = {},
                            onLongClick = triggerLongPress,
                        ),
                ) {
                    if (replyRef != null) {
                        ReplyQuoteBlock(
                            replyRef = replyRef,
                            isUser = false,
                            onClick = { onPressReplyQuote(replyRef.id) },
                        )
                    }
                    if (attachments.isNotEmpty()) {
                        MessageAttachmentGrid(
                            attachments = attachments,
                            isUser = false,
                            resolveAttachmentSource = resolveAttachmentSource,
                            onPressImage = onPressImage,
                            onLongPress = triggerLongPress,
                        )
                    }
                    if (jobAttachments.isNotEmpty()) {
                        MessageJobAttachmentsList(
                            jobs = jobAttachments,
                            isUser = false,
                            onOpenJob = onOpenJob,
                            onLongPress = triggerLongPress,
                        )
                    }
                    if (msg.htmlRenders.isNotEmpty()) {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            for (render in msg.htmlRenders) {
                                HtmlRenderCard(
                                    render = render,
                                    onNotify = onNotify,
                                )
                            }
                        }
                    }
                    if (hasText) {
                        val revealState = rememberStreamingRevealState(
                            messageId = msg.id,
                            status = msg.status,
                            fullText = msg.text,
                            onRevealGrow = onStreamingRevealGrow,
                        )
                        val parsedPlan = remember(msg.id, msg.status, msg.text) {
                            if (!msg.isStreaming && !msg.isError && !msg.isPending) {
                                ChatMarkdownCache.proposedPlan(msg.text)
                            } else {
                                null
                            }
                        }
                        if (parsedPlan != null) {
                            if (parsedPlan.beforePlanText.isNotBlank()) {
                                MarkdownMessageBody(
                                    text = parsedPlan.beforePlanText,
                                    isUser = false,
                                    muted = false,
                                    resolveAttachmentSource = resolveAttachmentSource,
                                    onOpenUrl = onOpenUrl,
                                    onCopyCode = onCopyCode,
                                    onPressImage = onPressImage,
                                    onLongPress = triggerLongPress,
                                    onNotify = onNotify,
                                    searchQuery = searchQuery,
                                    isActiveSearchMatch = isActiveSearchMatch,
                                )
                            }
                            ProposedPlanCard(
                                messageId = msg.id,
                                plan = parsedPlan,
                                showActions = isLatestAssistant && onApprovePlan != null && onPlanFeedback != null,
                                onProceed = { onApprovePlan?.invoke() },
                                onGiveFeedback = { onPlanFeedback?.invoke(msg) },
                            )
                            if (parsedPlan.afterPlanText.isNotBlank()) {
                                MarkdownMessageBody(
                                    text = parsedPlan.afterPlanText,
                                    isUser = false,
                                    muted = false,
                                    resolveAttachmentSource = resolveAttachmentSource,
                                    onOpenUrl = onOpenUrl,
                                    onCopyCode = onCopyCode,
                                    onPressImage = onPressImage,
                                    onLongPress = triggerLongPress,
                                    onNotify = onNotify,
                                    searchQuery = searchQuery,
                                    isActiveSearchMatch = isActiveSearchMatch,
                                )
                            }
                        } else if (revealState.displayText.isNotEmpty()) {
                            MarkdownMessageBody(
                                text = revealState.displayText,
                                isUser = false,
                                muted = false,
                                resolveAttachmentSource = resolveAttachmentSource,
                                onOpenUrl = onOpenUrl,
                                onCopyCode = onCopyCode,
                                onPressImage = onPressImage,
                                onLongPress = triggerLongPress,
                                onNotify = onNotify,
                                searchQuery = searchQuery,
                                isActiveSearchMatch = isActiveSearchMatch,
                                isStreaming = revealState.isRevealingOrFading,
                                fadeSession = revealState.fadeSession,
                            )
                        }

                        if (t3Links.isNotEmpty()) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                for ((label, url) in t3Links) {
                                    val tid = remember(url) { ChatLogic.extractT3ThreadId(url) }
                                    LiveT3ThreadLinkChip(
                                        label = label,
                                        url = url,
                                        peek = if (tid != null) t3ThreadPeeks[tid] else null,
                                        onRequestPeek = onRequestT3ThreadPeek,
                                        onPeekClick = { target ->
                                            if (onPeekT3Thread != null) {
                                                onPeekT3Thread(target)
                                            } else {
                                                onOpenUrl(target.url)
                                            }
                                        },
                                        onOpenUrl = onOpenUrl,
                                    )
                                }
                            }
                        }

                        if (revealState.wasEverStreaming) {
                            PcAnimatedVisibility(
                                visible = showStreamingCursor,
                                enter = fadeIn(tween(durationMillis = PcMotion.FadeFast, easing = PcMotion.EaseOut)),
                                exit = fadeOut(tween(durationMillis = 180, easing = PcMotion.EaseIn)),
                                label = "streamingCursorVisibility",
                            ) {
                                StreamingCursorIndicator()
                            }
                        }

                        if (previewUrl != null && !ChatLogic.isT3ThreadWebUrl(previewUrl)) {
                            linkPreview?.let { preview ->
                                LinkPreviewCard(
                                    preview = preview,
                                    fallbackUrl = previewUrl,
                                    isUser = false,
                                    onOpenUrl = onOpenUrl,
                                )
                            }
                        }
                    } else if (showStreamingCursor && msg.htmlRenders.isNotEmpty()) {
                        StreamingCursorIndicator()
                    }
                }
            }
        }

        if (msg.reactions.isNotEmpty()) {
            ChatReactionPill(
                reactions = msg.reactions,
                onClick = triggerLongPress,
            )
        }
    }
}

// ---------------------------------------------------------------- Swipe-to-reply row

@Composable
private fun SwipeableMessageRow(
    enabled: Boolean,
    onSwipeReply: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val colors = LocalPcColors.current
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val reducedMotion = rememberReducedMotion()
    val latestReducedMotion by rememberUpdatedState(reducedMotion)

    val dragDp = remember { Animatable(0f) }
    var thresholdReached by remember { mutableStateOf(false) }
    val currentOnSwipeReply by rememberUpdatedState(onSwipeReply)
    val showReplyIcon by remember { derivedStateOf { dragDp.value > 4f } }

    Box(
        contentAlignment = Alignment.CenterStart,
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (enabled) {
                    Modifier.pointerInput(enabled) {
                        var rawDxDp = 0f
                        detectHorizontalDragGestures(
                            onDragStart = {
                                rawDxDp = 0f
                                thresholdReached = false
                            },
                            onHorizontalDrag = { _, dragAmountPx ->
                                val deltaDp = with(density) { dragAmountPx.toDp().value }
                                rawDxDp = (rawDxDp + deltaDp).coerceAtLeast(0f)
                                val damped = ChatLogic.computeSwipeReplyOffset(rawDxDp)
                                scope.launch { dragDp.snapTo(damped) }
                                if (!thresholdReached && damped >= SWIPE_REPLY_THRESHOLD) {
                                    thresholdReached = true
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                } else if (thresholdReached && damped < SWIPE_REPLY_RESET_THRESHOLD) {
                                    thresholdReached = false
                                }
                            },
                            onDragEnd = {
                                val triggered = thresholdReached
                                thresholdReached = false
                                scope.launch {
                                    if (latestReducedMotion) {
                                        dragDp.snapTo(0f)
                                    } else {
                                        dragDp.animateTo(
                                            0f,
                                            spring(
                                                dampingRatio = Spring.DampingRatioMediumBouncy,
                                                stiffness = Spring.StiffnessMedium,
                                            ),
                                        )
                                    }
                                }
                                if (triggered) currentOnSwipeReply()
                            },
                            onDragCancel = {
                                thresholdReached = false
                                scope.launch {
                                    if (latestReducedMotion) {
                                        dragDp.snapTo(0f)
                                    } else {
                                        dragDp.animateTo(0f, spring(stiffness = Spring.StiffnessMedium))
                                    }
                                }
                            },
                        )
                    }
                } else {
                    Modifier
                }
            ),
    ) {
        if (enabled && showReplyIcon) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .offset {
                        val progress = ((dragDp.value - 12f) / (SWIPE_REPLY_THRESHOLD - 12f)).coerceIn(0f, 1f)
                        IntOffset(x = (progress * 8.dp.toPx()).roundToInt(), y = 0)
                    }
                    .size(32.dp)
                    .graphicsLayer {
                        alpha = ((dragDp.value - 12f) / (SWIPE_REPLY_THRESHOLD - 12f)).coerceIn(0f, 1f)
                    }
                    .clip(CircleShape)
                    .background(if (thresholdReached) colors.accentSoft else colors.surfaceRaised),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Reply,
                    contentDescription = "Reply",
                    tint = if (thresholdReached) colors.accent else colors.textDim,
                    modifier = Modifier.size(17.dp),
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .offset { IntOffset(x = dragDp.value.dp.roundToPx(), y = 0) },
        ) {
            content()
        }
    }
}

// ---------------------------------------------------------------- Live Activity Shimmer & Completed Progress

@Composable
private fun StreamingCursorIndicator(
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val accent = colors.accent
    val reducedMotion = rememberReducedMotion()
    val animScale = rememberAnimationDurationScale()
    val animated = !reducedMotion && animScale > 0.01f

    if (!animated) {
        Box(
            modifier = modifier
                .padding(top = 2.dp)
                .size(width = 16.dp, height = 10.dp)
                .drawBehind {
                    drawCircle(
                        color = accent.copy(alpha = 0.65f),
                        radius = 3.2.dp.toPx(),
                        center = Offset(5.dp.toPx(), size.height / 2f),
                    )
                },
        )
        return
    }

    val transition = rememberInfiniteTransition(label = "streamingCursor")
    val pulseState = transition.animateFloat(
        initialValue = 0.28f,
        targetValue = 0.88f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 800, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "streamingPulse",
    )
    Box(
        modifier = modifier
            .padding(top = 2.dp)
            .size(width = 16.dp, height = 10.dp)
            .drawBehind {
                // Plain fading cursor dot; no halo ring (docs/DESIGN.md: no glow).
                drawCircle(
                    color = accent.copy(alpha = pulseState.value),
                    radius = 3.dp.toPx(),
                    center = Offset(5.dp.toPx(), size.height / 2f),
                )
            },
    )
}

// ---------------------------------------------------------------- Rich Native Markdown Renderer

@Composable
private fun MarkdownMessageBody(
    text: String,
    isUser: Boolean,
    muted: Boolean,
    resolveAttachmentSource: (String) -> ChatAttachmentSource,
    onOpenUrl: (String) -> Unit,
    onCopyCode: (String) -> Unit,
    onPressImage: (PreviewImageItem) -> Unit,
    onLongPress: (() -> Unit)?,
    onNotify: (String) -> Unit = {},
    searchQuery: String = "",
    isActiveSearchMatch: Boolean = false,
    isStreaming: Boolean = false,
    fadeSession: StreamingFadeSession? = null,
    keyPrefix: String = "root",
) {
    val segments = remember(text, isStreaming) { ChatMarkdownCache.segments(text, cacheable = !isStreaming) }
    if (segments.isEmpty()) return

    Column(
        verticalArrangement = Arrangement.spacedBy(if (segments.size > 1) 10.dp else 0.dp),
        modifier = if (isUser) Modifier else Modifier.fillMaxWidth(),
    ) {
        segments.forEachIndexed { segIdx, seg ->
            val segKey = "$keyPrefix:s$segIdx"
            when (seg) {
                is MessageSegment.CodeBlock -> {
                    if (seg.lang.equals("mermaid", ignoreCase = true)) {
                        MermaidDiagramCard(
                            code = seg.code,
                            isUser = isUser,
                            onCopyCode = onCopyCode,
                            onLongPress = onLongPress,
                            onNotify = onNotify,
                            modifier = Modifier.streamingFadeAlpha("$segKey:mermaid", fadeSession),
                        )
                    } else {
                        CodeBlockCard(
                            lang = seg.lang,
                            code = seg.code,
                            isUser = isUser,
                            onCopyCode = onCopyCode,
                            onLongPress = onLongPress,
                            searchQuery = searchQuery,
                            isActiveSearchMatch = isActiveSearchMatch,
                            isStreaming = isStreaming,
                            fadeKey = "$segKey:code",
                            fadeSession = fadeSession,
                        )
                    }
                }

                is MessageSegment.Table -> MarkdownTableCard(
                    headers = seg.headers,
                    alignments = seg.alignments,
                    rows = seg.rows,
                    isUser = isUser,
                    onOpenUrl = onOpenUrl,
                    onLongPress = onLongPress,
                    searchQuery = searchQuery,
                    isActiveSearchMatch = isActiveSearchMatch,
                    fadeKey = "$segKey:table",
                    fadeSession = fadeSession,
                )

                is MessageSegment.Image -> MarkdownImageCard(
                    url = seg.url,
                    alt = seg.alt,
                    linkUrl = seg.linkUrl,
                    isUser = isUser,
                    resolveAttachmentSource = resolveAttachmentSource,
                    onPressImage = onPressImage,
                    onLongPress = onLongPress,
                    modifier = Modifier.streamingFadeAlpha("$segKey:img", fadeSession),
                )

                is MessageSegment.Details -> DetailsBlockCard(
                    summary = seg.summary,
                    body = seg.body,
                    initiallyOpen = seg.initiallyOpen,
                    isUser = isUser,
                    muted = muted,
                    resolveAttachmentSource = resolveAttachmentSource,
                    onOpenUrl = onOpenUrl,
                    onCopyCode = onCopyCode,
                    onPressImage = onPressImage,
                    onLongPress = onLongPress,
                    onNotify = onNotify,
                    searchQuery = searchQuery,
                    isActiveSearchMatch = isActiveSearchMatch,
                    isStreaming = isStreaming,
                    keyPrefix = "$segKey:details",
                    fadeSession = fadeSession,
                )

                is MessageSegment.Text -> MarkdownTextBlock(
                    text = seg.text,
                    isUser = isUser,
                    muted = muted,
                    onOpenUrl = onOpenUrl,
                    searchQuery = searchQuery,
                    isActiveSearchMatch = isActiveSearchMatch,
                    isStreaming = isStreaming,
                    segmentKey = segKey,
                    fadeSession = fadeSession,
                )
            }
        }
    }

    if (fadeSession != null && fadeSession.isCapturingBaseline && keyPrefix == "root") {
        SideEffect {
            fadeSession.finishBaselineCapture()
        }
    }
}

@Composable
private fun DetailsBlockCard(
    summary: String,
    body: String,
    initiallyOpen: Boolean,
    isUser: Boolean,
    muted: Boolean,
    resolveAttachmentSource: (String) -> ChatAttachmentSource,
    onOpenUrl: (String) -> Unit,
    onCopyCode: (String) -> Unit,
    onPressImage: (PreviewImageItem) -> Unit,
    onLongPress: (() -> Unit)?,
    onNotify: (String) -> Unit,
    searchQuery: String = "",
    isActiveSearchMatch: Boolean = false,
    isStreaming: Boolean = false,
    keyPrefix: String = "details",
    fadeSession: StreamingFadeSession? = null,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val reducedMotion = rememberReducedMotion()
    val hasSearchHitInside = remember(body, searchQuery) {
        searchQuery.isNotBlank() && body.contains(searchQuery, ignoreCase = true)
    }
    var expanded by remember(summary, body, initiallyOpen) { mutableStateOf(initiallyOpen) }
    val isExpanded = expanded || hasSearchHitInside
    val chevronRotation by animateFloatAsState(
        targetValue = if (isExpanded) 90f else 0f,
        animationSpec = PcMotion.snappySpec(reducedMotion),
        label = "detailsChevronRotation",
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .streamingFadeAlpha("$keyPrefix:card", fadeSession)
            .clip(RoundedCornerShape(12.dp))
            .background(if (isUser) colors.bg else colors.surface)
            .border(0.5.dp, colors.hairline, RoundedCornerShape(12.dp)),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .pcHoverHighlight()
                .clickable { expanded = !expanded }
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.KeyboardArrowRight,
                contentDescription = if (isExpanded) "Collapse details" else "Expand details",
                tint = colors.accent,
                modifier = Modifier
                    .size(16.dp)
                    .graphicsLayer { rotationZ = chevronRotation },
            )
            Text(
                text = summary.ifBlank { "Details" },
                color = colors.text,
                style = type.body.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        WorkLogExpandVisibility(
            visible = isExpanded && body.isNotBlank(),
            label = "detailsBlockExpand",
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                HorizontalDivider(color = colors.hairline, thickness = 0.5.dp)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    MarkdownMessageBody(
                        text = body,
                        isUser = isUser,
                        muted = muted,
                        resolveAttachmentSource = resolveAttachmentSource,
                        onOpenUrl = onOpenUrl,
                        onCopyCode = onCopyCode,
                        onPressImage = onPressImage,
                        onLongPress = onLongPress,
                        onNotify = onNotify,
                        searchQuery = searchQuery,
                        isActiveSearchMatch = isActiveSearchMatch,
                        isStreaming = isStreaming,
                        fadeSession = fadeSession,
                        keyPrefix = "$keyPrefix:body",
                    )
                }
            }
        }
    }
}

@Immutable
internal sealed interface MdBlock {
    @Immutable
    data class Heading(val level: Int, val text: String) : MdBlock

    @Immutable
    data class Blockquote(
        val lines: List<String>,
        val indent: Int = 0,
        val depth: Int = 1,
    ) : MdBlock

    @Immutable
    data class BulletItem(val indent: Int, val text: String) : MdBlock

    @Immutable
    data class OrderedItem(val indent: Int, val marker: String, val text: String) : MdBlock

    @Immutable
    data object HorizontalRule : MdBlock

    @Immutable
    data class Paragraph(val text: String) : MdBlock
}

private val mdHeadingRe = Regex("""^(#{1,6})\s+(.+)$""")
private val mdHrRe = Regex("""^([-*_])\1{2,}\s*$""")
private val mdBulletRe = Regex("""^([ \t]*)[-*+]\s+(.+)$""")
private val mdOrderedRe = Regex("""^([ \t]*)(\d+[.)])\s+(.+)$""")
private val mdQuoteRe = Regex("""^([ \t]*)((?:>[ \t]*)+)(.*)$""")

private data class ParsedQuoteLine(
    val indent: Int,
    val depth: Int,
    val content: String,
)

private fun parseQuoteLine(line: String): ParsedQuoteLine? {
    val m = mdQuoteRe.matchEntire(line) ?: return null
    val indent = (m.groupValues[1].replace("\t", "  ").length / 2).coerceAtMost(3)
    val depth = m.groupValues[2].count { it == '>' }.coerceIn(1, 3)
    val content = m.groupValues[3].trimEnd()
    return ParsedQuoteLine(indent = indent, depth = depth, content = content)
}

internal fun parseMarkdownBlocks(raw: String): List<MdBlock> {
    val normalized = ChatLogic.normalizeMarkdownForDisplay(raw).replace("\r\n", "\n").replace("\r", "\n")
    val lines = normalized.split('\n')
    val blocks = mutableListOf<MdBlock>()
    val paraBuf = mutableListOf<String>()

    fun flushPara() {
        if (paraBuf.isNotEmpty()) {
            blocks.add(MdBlock.Paragraph(paraBuf.joinToString("\n")))
            paraBuf.clear()
        }
    }

    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        val trimmed = line.trim()
        if (trimmed.isEmpty()) {
            flushPara()
            i += 1
            continue
        }
        if (mdHrRe.matches(trimmed)) {
            flushPara()
            blocks.add(MdBlock.HorizontalRule)
            i += 1
            continue
        }
        val heading = mdHeadingRe.matchEntire(trimmed)
        if (heading != null) {
            flushPara()
            blocks.add(MdBlock.Heading(heading.groupValues[1].length, heading.groupValues[2].trim()))
            i += 1
            continue
        }
        val quoteStart = parseQuoteLine(line)
        if (quoteStart != null) {
            flushPara()
            val quoteLines = mutableListOf(quoteStart.content)
            val indent = quoteStart.indent
            val depth = quoteStart.depth
            i += 1
            while (i < lines.size) {
                val nextLine = lines[i]
                val nextTrimmed = nextLine.trim()
                if (nextTrimmed.isEmpty()) break
                val qm = parseQuoteLine(nextLine)
                if (qm != null) {
                    if (qm.indent != indent || qm.depth != depth) break
                    quoteLines.add(qm.content)
                    i += 1
                    continue
                }
                // CommonMark lazy continuation: a non-blank text line immediately following a
                // non-blank quote line continues the quote unless it starts a new block structure.
                if (
                    quoteLines.lastOrNull()?.isNotBlank() == true &&
                    !mdHrRe.matches(nextTrimmed) &&
                    !mdHeadingRe.matches(nextTrimmed) &&
                    !mdBulletRe.matches(nextLine) &&
                    !mdOrderedRe.matches(nextLine)
                ) {
                    quoteLines.add(nextTrimmed)
                    i += 1
                    continue
                }
                break
            }
            while (quoteLines.isNotEmpty() && quoteLines.first().isBlank()) {
                quoteLines.removeAt(0)
            }
            while (quoteLines.isNotEmpty() && quoteLines.last().isBlank()) {
                quoteLines.removeAt(quoteLines.lastIndex)
            }
            if (quoteLines.isNotEmpty()) {
                blocks.add(MdBlock.Blockquote(lines = quoteLines, indent = indent, depth = depth))
            }
            continue
        }
        val bullet = mdBulletRe.matchEntire(line)
        if (bullet != null) {
            flushPara()
            val indentLevel = (bullet.groupValues[1].replace("\t", "  ").length / 2).coerceAtMost(3)
            blocks.add(MdBlock.BulletItem(indentLevel, bullet.groupValues[2]))
            i += 1
            continue
        }
        val ordered = mdOrderedRe.matchEntire(line)
        if (ordered != null) {
            flushPara()
            val indentLevel = (ordered.groupValues[1].replace("\t", "  ").length / 2).coerceAtMost(3)
            blocks.add(MdBlock.OrderedItem(indentLevel, ordered.groupValues[2], ordered.groupValues[3]))
            i += 1
            continue
        }
        paraBuf.add(line)
        i += 1
    }
    flushPara()
    return blocks
}

@Composable
private fun MarkdownTextBlock(
    text: String,
    isUser: Boolean,
    muted: Boolean,
    onOpenUrl: (String) -> Unit,
    searchQuery: String = "",
    isActiveSearchMatch: Boolean = false,
    isStreaming: Boolean = false,
    segmentKey: String = "t0",
    fadeSession: StreamingFadeSession? = null,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val textColor = if (muted) colors.textDim else colors.text
    val bulletColor = if (muted) colors.textFaint else colors.textDim
    val inlineCodeBg = if (isUser) colors.bg else colors.surfaceRaised
    val quoteCodeBg = if (isUser) colors.surface else colors.surfaceRaised
    val lineHeight = if (isUser) 22.sp else 23.5.sp
    val bodyStyle = type.body.copy(fontSize = 15.sp, lineHeight = lineHeight)
    val blocks = remember(text, isStreaming) { ChatMarkdownCache.blocks(text, cacheable = !isStreaming) }
    val hlBg = if (isActiveSearchMatch) colors.accent else colors.accent.copy(alpha = 0.26f)
    val hlFg = if (isActiveSearchMatch) colors.onAccent else colors.text
    val cacheableInline = !isStreaming
    // Per-block inline cache so streaming updates only re-parse the single growing tail block (O(1) hits for prior blocks).
    val inlineCache = remember(
        textColor,
        colors.textDim,
        colors.accent,
        inlineCodeBg,
        quoteCodeBg,
        searchQuery,
        hlBg,
        hlFg,
        onOpenUrl,
    ) { HashMap<MdBlock, AnnotatedString?>() }
    val blockAnnotatedStrings = remember(blocks, inlineCache, cacheableInline) {
        val currentKeys = HashSet<MdBlock>(blocks.size * 2)
        val result = blocks.map { block ->
            currentKeys.add(block)
            if (inlineCache.containsKey(block)) {
                inlineCache[block]
            } else {
                val built = when (block) {
                    is MdBlock.Heading -> applySearchHighlight(
                        source = buildInlineAnnotatedString(
                            raw = block.text,
                            textColor = if (block.level == 6) colors.textDim else textColor,
                            accentColor = colors.accent,
                            codeBg = inlineCodeBg,
                            cacheable = cacheableInline,
                            onOpenUrl = onOpenUrl,
                        ),
                        query = searchQuery,
                        highlightBg = hlBg,
                        highlightFg = hlFg,
                    )

                    is MdBlock.HorizontalRule -> null

                    is MdBlock.Blockquote -> applySearchHighlight(
                        source = buildInlineAnnotatedString(
                            raw = block.lines.joinToString("\n"),
                            textColor = colors.textDim,
                            accentColor = colors.accent,
                            codeBg = quoteCodeBg,
                            cacheable = cacheableInline,
                            onOpenUrl = onOpenUrl,
                        ),
                        query = searchQuery,
                        highlightBg = hlBg,
                        highlightFg = hlFg,
                    )

                    is MdBlock.BulletItem -> applySearchHighlight(
                        source = buildInlineAnnotatedString(
                            raw = block.text,
                            textColor = textColor,
                            accentColor = colors.accent,
                            codeBg = inlineCodeBg,
                            cacheable = cacheableInline,
                            onOpenUrl = onOpenUrl,
                        ),
                        query = searchQuery,
                        highlightBg = hlBg,
                        highlightFg = hlFg,
                    )

                    is MdBlock.OrderedItem -> applySearchHighlight(
                        source = buildInlineAnnotatedString(
                            raw = block.text,
                            textColor = textColor,
                            accentColor = colors.accent,
                            codeBg = inlineCodeBg,
                            cacheable = cacheableInline,
                            onOpenUrl = onOpenUrl,
                        ),
                        query = searchQuery,
                        highlightBg = hlBg,
                        highlightFg = hlFg,
                    )

                    is MdBlock.Paragraph -> applySearchHighlight(
                        source = buildInlineAnnotatedString(
                            raw = block.text,
                            textColor = textColor,
                            accentColor = colors.accent,
                            codeBg = inlineCodeBg,
                            cacheable = cacheableInline,
                            onOpenUrl = onOpenUrl,
                        ),
                        query = searchQuery,
                        highlightBg = hlBg,
                        highlightFg = hlFg,
                    )
                }
                inlineCache[block] = built
                built
            }
        }
        if (inlineCache.size > currentKeys.size + 16) {
            inlineCache.keys.retainAll(currentKeys)
        }
        result
    }

    Column(
        verticalArrangement = Arrangement.spacedBy(if (isUser) 5.dp else 7.dp),
        modifier = if (isUser) Modifier else Modifier.fillMaxWidth(),
    ) {
        blocks.forEachIndexed { idx, block ->
            val annotated = blockAnnotatedStrings[idx]
            when (block) {
                is MdBlock.Heading -> {
                    val fontSize = when (block.level) {
                        1 -> 18.sp
                        2 -> 17.sp
                        3 -> 16.sp
                        4 -> 15.sp
                        else -> 14.5.sp
                    }
                    val weight = if (block.level <= 4) FontWeight.SemiBold else FontWeight.Medium
                    val headingColor = if (block.level == 6) colors.textDim else textColor
                    StreamingFadeText(
                        baseText = annotated ?: AnnotatedString(block.text),
                        defaultColor = headingColor,
                        blockKey = "$segmentKey:h:$idx",
                        fadeSession = fadeSession,
                        style = type.cardTitle.copy(
                            fontSize = fontSize,
                            lineHeight = (fontSize.value + 6f).sp,
                            fontWeight = weight,
                        ),
                    )
                }

                is MdBlock.HorizontalRule -> {
                    HorizontalDivider(
                        color = colors.hairline,
                        thickness = 0.5.dp,
                        modifier = Modifier
                            .padding(vertical = 4.dp)
                            .streamingFadeAlpha("$segmentKey:hr:$idx", fadeSession),
                    )
                }

                is MdBlock.Blockquote -> {
                    val chromeAlpha = rememberStreamingContainerAlpha("$segmentKey:bq:$idx", fadeSession)
                    val baseBg = if (isUser) colors.bg else colors.surface
                    val barColor = (if (muted) colors.textFaint else colors.accent.copy(alpha = 0.65f))
                        .let { it.copy(alpha = it.alpha * chromeAlpha) }
                    val nestedBarColor = (if (muted) colors.textFaint.copy(alpha = 0.6f) else colors.accent.copy(alpha = 0.35f))
                        .let { it.copy(alpha = it.alpha * chromeAlpha) }
                    val startPad = ((block.indent * 14) + ((block.depth - 1).coerceAtLeast(0) * 10)).dp
                    Row(
                        modifier = Modifier
                            .then(if (isUser) Modifier else Modifier.fillMaxWidth())
                            .padding(start = startPad)
                            .height(IntrinsicSize.Min)
                            .clip(BlockquoteShape)
                            .background(baseBg.copy(alpha = baseBg.alpha * chromeAlpha)),
                    ) {
                        Box(
                            modifier = Modifier
                                .width(3.dp)
                                .fillMaxHeight()
                                .background(barColor),
                        )
                        if (block.depth > 1) {
                            repeat((block.depth - 1).coerceAtMost(2)) {
                                Box(
                                    modifier = Modifier
                                        .padding(start = 3.dp)
                                        .width(2.dp)
                                        .fillMaxHeight()
                                        .background(nestedBarColor),
                                )
                            }
                        }
                        StreamingFadeText(
                            baseText = annotated ?: AnnotatedString(block.lines.joinToString("\n")),
                            defaultColor = colors.textDim,
                            blockKey = "$segmentKey:bqt:$idx",
                            fadeSession = fadeSession,
                            style = type.body.copy(fontSize = 14.5.sp, lineHeight = 21.5.sp),
                            modifier = Modifier
                                .weight(1f, fill = !isUser)
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }

                is MdBlock.BulletItem -> {
                    val markerAlpha = rememberStreamingContainerAlpha("$segmentKey:bm:$idx", fadeSession)
                    Row(
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .then(if (isUser) Modifier else Modifier.fillMaxWidth())
                            .padding(start = (block.indent * 14).dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .padding(top = 8.dp)
                                .size(5.dp)
                                .clip(CircleShape)
                                .background(bulletColor.copy(alpha = bulletColor.alpha * markerAlpha)),
                        )
                        StreamingFadeText(
                            baseText = annotated ?: AnnotatedString(block.text),
                            defaultColor = textColor,
                            blockKey = "$segmentKey:bt:$idx",
                            fadeSession = fadeSession,
                            style = bodyStyle,
                            modifier = Modifier.weight(1f, fill = !isUser),
                        )
                    }
                }

                is MdBlock.OrderedItem -> {
                    val markerAlpha = rememberStreamingContainerAlpha("$segmentKey:om:$idx", fadeSession)
                    Row(
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier
                            .then(if (isUser) Modifier else Modifier.fillMaxWidth())
                            .padding(start = (block.indent * 14).dp),
                    ) {
                        Text(
                            text = block.marker,
                            style = type.body.tabular().copy(
                                fontSize = 14.sp,
                                lineHeight = lineHeight,
                                fontWeight = FontWeight.Medium,
                            ),
                            color = bulletColor.copy(alpha = bulletColor.alpha * markerAlpha),
                            modifier = Modifier.widthIn(min = 20.dp),
                        )
                        StreamingFadeText(
                            baseText = annotated ?: AnnotatedString(block.text),
                            defaultColor = textColor,
                            blockKey = "$segmentKey:ot:$idx",
                            fadeSession = fadeSession,
                            style = bodyStyle,
                            modifier = Modifier.weight(1f, fill = !isUser),
                        )
                    }
                }

                is MdBlock.Paragraph -> {
                    StreamingFadeText(
                        baseText = annotated ?: AnnotatedString(block.text),
                        defaultColor = textColor,
                        blockKey = "$segmentKey:p:$idx",
                        fadeSession = fadeSession,
                        style = bodyStyle,
                    )
                }
            }
        }
    }
}

private const val INLINE_CODE_INNER_PAD = "\u2009" // thin space inside code highlight pill
private const val INLINE_CODE_OUTER_GAP = "\u200A" // hair space separating pill from adjacent punctuation

private fun InlineToken.firstPlainChar(): Char? = when (this) {
    is InlineToken.Text -> text.firstOrNull()
    is InlineToken.Code -> code.firstOrNull()
    is InlineToken.Bold -> children.firstNotNullOfOrNull { it.firstPlainChar() }
    is InlineToken.Italic -> children.firstNotNullOfOrNull { it.firstPlainChar() }
    is InlineToken.Strike -> children.firstNotNullOfOrNull { it.firstPlainChar() }
    is InlineToken.Link -> children.firstNotNullOfOrNull { it.firstPlainChar() }
}

private fun extractInlinePlainText(tokens: List<InlineToken>): String = buildString {
    fun appendPlain(tok: InlineToken) {
        when (tok) {
            is InlineToken.Text -> append(tok.text)
            is InlineToken.Code -> append(tok.code)
            is InlineToken.Bold -> tok.children.forEach(::appendPlain)
            is InlineToken.Italic -> tok.children.forEach(::appendPlain)
            is InlineToken.Strike -> tok.children.forEach(::appendPlain)
            is InlineToken.Link -> tok.children.forEach(::appendPlain)
        }
    }
    tokens.forEach(::appendPlain)
}

internal fun applySearchHighlight(
    source: AnnotatedString,
    query: String,
    highlightBg: Color,
    highlightFg: Color,
): AnnotatedString {
    val needle = query.trim()
    if (needle.isEmpty() || source.text.isEmpty()) return source
    val ranges = ChatLogic.findSearchMatchRanges(source.text, needle)
    if (ranges.isEmpty()) return source
    val style = SpanStyle(
        background = highlightBg,
        color = highlightFg,
        fontWeight = FontWeight.SemiBold,
    )
    return buildAnnotatedString {
        append(source)
        for (range in ranges) {
            addStyle(style, start = range.first, end = range.last + 1)
        }
    }
}

internal fun buildInlineAnnotatedString(
    raw: String,
    textColor: Color,
    accentColor: Color,
    codeBg: Color,
    codeFontSize: TextUnit = 13.sp,
    clickableLinks: Boolean = true,
    cacheable: Boolean = true,
    onOpenUrl: (String) -> Unit,
): AnnotatedString {
    val tokens = ChatMarkdownCache.inlineTokens(raw, cacheable = cacheable)
    return buildAnnotatedString {
        withStyle(SpanStyle(color = textColor)) {
            appendInlineTokens(
                tokens = tokens,
                accentColor = accentColor,
                codeBg = codeBg,
                codeFontSize = codeFontSize,
                clickableLinks = clickableLinks,
                onOpenUrl = onOpenUrl,
            )
        }
    }
}

private fun findNextPlainChar(tokens: List<InlineToken>, startIdx: Int, fallback: Char?): Char? {
    for (j in startIdx until tokens.size) {
        tokens[j].firstPlainChar()?.let { return it }
    }
    return fallback
}

internal fun AnnotatedString.Builder.appendInlineTokens(
    tokens: List<InlineToken>,
    accentColor: Color,
    codeBg: Color,
    codeColor: Color = Color.Unspecified,
    codeFontSize: TextUnit = 13.sp,
    initialLastChar: Char? = null,
    followingChar: Char? = null,
    clickableLinks: Boolean = true,
    onOpenUrl: (String) -> Unit,
): Char? {
    var lastChar = initialLastChar
    tokens.forEachIndexed { idx, tok ->
        val nextChar = findNextPlainChar(tokens, idx + 1, followingChar)
        when (tok) {
            is InlineToken.Text -> {
                append(tok.text)
                tok.text.lastOrNull()?.let { lastChar = it }
            }

            is InlineToken.Bold -> {
                withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) {
                    lastChar = appendInlineTokens(
                        tokens = tok.children,
                        accentColor = accentColor,
                        codeBg = codeBg,
                        codeColor = codeColor,
                        codeFontSize = codeFontSize,
                        initialLastChar = lastChar,
                        followingChar = nextChar,
                        clickableLinks = clickableLinks,
                        onOpenUrl = onOpenUrl,
                    )
                }
            }

            is InlineToken.Italic -> {
                withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                    lastChar = appendInlineTokens(
                        tokens = tok.children,
                        accentColor = accentColor,
                        codeBg = codeBg,
                        codeColor = codeColor,
                        codeFontSize = codeFontSize,
                        initialLastChar = lastChar,
                        followingChar = nextChar,
                        clickableLinks = clickableLinks,
                        onOpenUrl = onOpenUrl,
                    )
                }
            }

            is InlineToken.Strike -> {
                withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                    lastChar = appendInlineTokens(
                        tokens = tok.children,
                        accentColor = accentColor,
                        codeBg = codeBg,
                        codeColor = codeColor,
                        codeFontSize = codeFontSize,
                        initialLastChar = lastChar,
                        followingChar = nextChar,
                        clickableLinks = clickableLinks,
                        onOpenUrl = onOpenUrl,
                    )
                }
            }

            is InlineToken.Code -> {
                val hasPillBg = codeBg != Color.Transparent && codeBg != Color.Unspecified
                if (hasPillBg && lastChar?.isWhitespace() == false) {
                    append(INLINE_CODE_OUTER_GAP)
                }
                withStyle(
                    SpanStyle(
                        color = codeColor,
                        background = if (hasPillBg) codeBg else Color.Unspecified,
                        fontFamily = PcMonoFontFamily,
                        fontSize = codeFontSize,
                        letterSpacing = 0.sp,
                    )
                ) {
                    if (hasPillBg) {
                        append("$INLINE_CODE_INNER_PAD${tok.code}$INLINE_CODE_INNER_PAD")
                    } else {
                        append(tok.code)
                    }
                }
                if (hasPillBg && nextChar != null && !nextChar.isWhitespace()) {
                    append(INLINE_CODE_OUTER_GAP)
                    lastChar = INLINE_CODE_OUTER_GAP[0]
                } else {
                    lastChar = tok.code.lastOrNull() ?: lastChar
                }
            }

            is InlineToken.Link -> {
                val localFilePath = ChatLogic.resolveLocalFilePath(tok.url)
                if (localFilePath != null) {
                    val hasPillBg = codeBg != Color.Transparent && codeBg != Color.Unspecified
                    val labelText = extractInlinePlainText(tok.children).ifBlank { localFilePath }
                    if (hasPillBg && lastChar?.isWhitespace() == false) {
                        append(INLINE_CODE_OUTER_GAP)
                    }
                    val fileSpanStyle = SpanStyle(
                        color = codeColor,
                        background = if (hasPillBg) codeBg else Color.Unspecified,
                        fontFamily = PcMonoFontFamily,
                        fontSize = codeFontSize,
                        letterSpacing = 0.sp,
                    )
                    if (clickableLinks) {
                        withLink(
                            LinkAnnotation.Clickable(
                                tag = tok.url,
                                styles = TextLinkStyles(style = fileSpanStyle),
                                linkInteractionListener = { onOpenUrl(tok.url) },
                            )
                        ) {
                            if (hasPillBg) {
                                append("$INLINE_CODE_INNER_PAD$labelText$INLINE_CODE_INNER_PAD")
                            } else {
                                append(labelText)
                            }
                        }
                    } else {
                        withStyle(fileSpanStyle) {
                            if (hasPillBg) {
                                append("$INLINE_CODE_INNER_PAD$labelText$INLINE_CODE_INNER_PAD")
                            } else {
                                append(labelText)
                            }
                        }
                    }
                    if (hasPillBg && nextChar != null && !nextChar.isWhitespace()) {
                        append(INLINE_CODE_OUTER_GAP)
                        lastChar = INLINE_CODE_OUTER_GAP[0]
                    } else {
                        lastChar = labelText.lastOrNull() ?: lastChar
                    }
                } else {
                    val resolved = ChatLogic.resolveChatLinkUrl(tok.url)
                    if (resolved != null && clickableLinks) {
                        withLink(
                            LinkAnnotation.Clickable(
                                tag = resolved,
                                styles = TextLinkStyles(
                                    style = SpanStyle(
                                        color = accentColor,
                                        textDecoration = TextDecoration.Underline,
                                    )
                                ),
                                linkInteractionListener = { onOpenUrl(resolved) },
                            )
                        ) {
                            lastChar = appendInlineTokens(
                                tokens = tok.children,
                                accentColor = accentColor,
                                codeBg = codeBg,
                                codeColor = codeColor,
                                codeFontSize = codeFontSize,
                                initialLastChar = lastChar,
                                followingChar = nextChar,
                                clickableLinks = clickableLinks,
                                onOpenUrl = onOpenUrl,
                            )
                        }
                    } else {
                        withStyle(
                            SpanStyle(
                                color = accentColor,
                                textDecoration = if (resolved != null) TextDecoration.Underline else TextDecoration.None,
                            )
                        ) {
                            lastChar = appendInlineTokens(
                                tokens = tok.children,
                                accentColor = accentColor,
                                codeBg = codeBg,
                                codeColor = codeColor,
                                codeFontSize = codeFontSize,
                                initialLastChar = lastChar,
                                followingChar = nextChar,
                                clickableLinks = clickableLinks,
                                onOpenUrl = onOpenUrl,
                            )
                        }
                    }
                }
            }
        }
    }
    return lastChar
}

// ---------------------------------------------------------------- Code Block Card

private const val CODE_FOLD_THRESHOLD_LINES = 18
private const val CODE_FOLD_PREVIEW_LINES = 14

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CodeBlockCard(
    lang: String,
    code: String,
    isUser: Boolean,
    onCopyCode: (String) -> Unit,
    onLongPress: (() -> Unit)?,
    searchQuery: String = "",
    isActiveSearchMatch: Boolean = false,
    isStreaming: Boolean = false,
    fadeKey: String = "code",
    fadeSession: StreamingFadeSession? = null,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val reducedMotion = rememberReducedMotion()
    var justCopied by remember(code) { mutableStateOf(false) }
    var copyNonce by remember(code) { mutableIntStateOf(0) }
    val cardJustEntered = remember(fadeKey, fadeSession) {
        fadeSession?.registerContainer("$fadeKey:card") == true
    }

    val lines = remember(code) { code.split('\n') }
    val totalLines = lines.size
    val isFoldable = totalLines > CODE_FOLD_THRESHOLD_LINES
    val searchHitsFoldedTail = remember(code, lines, searchQuery, isFoldable) {
        if (!isFoldable || searchQuery.isBlank()) false
        else lines.drop(CODE_FOLD_PREVIEW_LINES).any { it.contains(searchQuery, ignoreCase = true) }
    }
    var expanded by remember(code) { mutableStateOf(false) }
    val showAll = !isFoldable || expanded || searchHitsFoldedTail
    val displayedCode = remember(code, lines, showAll) {
        if (showAll) code else lines.take(CODE_FOLD_PREVIEW_LINES).joinToString("\n")
    }

    val diffStats = remember(lang, code) {
        if (CodeSyntaxHighlighter.isDiffLanguage(lang)) CodeSyntaxHighlighter.computeDiffStats(code) else null
    }

    val hlBg = if (isActiveSearchMatch) colors.accent else colors.accent.copy(alpha = 0.26f)
    val hlFg = if (isActiveSearchMatch) colors.onAccent else colors.text
    val codeAnnotated = remember(displayedCode, lang, colors, searchQuery, isActiveSearchMatch, hlBg, hlFg, isStreaming) {
        val highlighted = ChatMarkdownCache.syntaxHighlight(
            code = displayedCode,
            lang = lang,
            colors = colors,
            cacheable = !isStreaming,
        )
        applySearchHighlight(
            source = highlighted,
            query = searchQuery,
            highlightBg = hlBg,
            highlightFg = hlFg,
        )
    }

    LaunchedEffect(copyNonce) {
        if (copyNonce > 0) {
            justCopied = true
            delay(ChatMotionDefaults.CODE_COPY_RESET_MS)
            justCopied = false
        }
    }

    val copyInteraction = remember { MutableInteractionSource() }
    val copyPillBg by animateColorAsState(
        targetValue = if (justCopied) colors.accentSoft else colors.surfaceRaised,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
        label = "codeCopyBg",
    )
    val copyLabelColor by animateColorAsState(
        targetValue = if (justCopied) colors.accent else colors.textDim,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
        label = "codeCopyTextColor",
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .streamingFadeAlpha("$fadeKey:card", fadeSession)
            .clip(CodeCardShape)
            .background(if (isUser) colors.bg else colors.surface)
            .border(0.5.dp, colors.hairline, CodeCardShape),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 10.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
        ) {
            Text(
                text = lang.ifBlank { "code" },
                color = colors.textFaint,
                fontFamily = PcMonoFontFamily,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            if (diffStats != null && diffStats.hasChanges) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (diffStats.added > 0) {
                        Text(
                            text = "+${diffStats.added}",
                            color = colors.ok,
                            style = type.micro.tabular().copy(fontWeight = FontWeight.SemiBold),
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(colors.okSoft)
                                .padding(horizontal = 6.dp, vertical = 1.dp),
                        )
                    }
                    if (diffStats.removed > 0) {
                        Text(
                            text = "-${diffStats.removed}",
                            color = colors.bad,
                            style = type.micro.tabular().copy(fontWeight = FontWeight.SemiBold),
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(colors.badSoft)
                                .padding(horizontal = 6.dp, vertical = 1.dp),
                        )
                    }
                }
            }

            Box(modifier = Modifier.weight(1f))

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier
                    .pcPressScale(interactionSource = copyInteraction, pressedScale = 0.94f)
                    .animateContentSize(animationSpec = PcMotion.snappySpec(reducedMotion))
                    .clip(RoundedCornerShape(999.dp))
                    .background(copyPillBg)
                    .clickable(
                        interactionSource = copyInteraction,
                        indication = ripple(),
                    ) {
                        onCopyCode(code)
                        copyNonce += 1
                    }
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            ) {
                CopyCheckmarkIcon(
                    copied = justCopied,
                    copyTint = colors.textDim,
                    copiedTint = colors.accent,
                    iconSize = 12.dp,
                    copyContentDescription = "Copy code",
                    copiedContentDescription = "Copied",
                    label = "codeCopyIconMorph",
                )
                AnimatedContent(
                    targetState = justCopied,
                    transitionSpec = {
                        if (reducedMotion) {
                            ContentTransform(
                                targetContentEnter = EnterTransition.None,
                                initialContentExit = ExitTransition.None,
                                sizeTransform = SizeTransform(clip = false),
                            )
                        } else {
                            ContentTransform(
                                targetContentEnter = fadeIn(
                                    animationSpec = tween(durationMillis = PcMotion.FadeFast, easing = PcMotion.EaseOut),
                                ),
                                initialContentExit = fadeOut(
                                    animationSpec = tween(durationMillis = 110, easing = PcMotion.EaseIn),
                                ),
                                sizeTransform = SizeTransform(clip = false),
                            )
                        }
                    },
                    label = "codeCopyLabelMorph",
                ) { copied ->
                    Text(
                        text = if (copied) "Copied" else "Copy",
                        color = copyLabelColor,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
        HorizontalDivider(color = colors.hairline, thickness = 0.5.dp)
        val codeScrollState = rememberScrollState()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .pcHorizontalWheelScroll(codeScrollState)
                .horizontalScroll(codeScrollState)
                .pcPointerHand()
                .combinedClickable(
                    onClick = {
                        onCopyCode(code)
                        copyNonce += 1
                    },
                    onLongClick = onLongPress,
                )
                .padding(horizontal = 10.dp, vertical = 9.dp),
        ) {
            StreamingFadeText(
                baseText = codeAnnotated,
                defaultColor = colors.text,
                blockKey = "$fadeKey:body",
                fadeSession = fadeSession,
                settleIfNew = cardJustEntered,
                style = MonoTextStyle.copy(
                    fontSize = 12.5.sp,
                    lineHeight = 18.sp,
                ),
            )
        }
        if (isFoldable) {
            HorizontalDivider(color = colors.hairline, thickness = 0.5.dp)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
                modifier = Modifier
                    .fillMaxWidth()
                    .pcHoverHighlight()
                    .clickable { expanded = !expanded }
                    .padding(vertical = 7.dp),
            ) {
                Icon(
                    imageVector = if (showAll) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = null,
                    tint = colors.accent,
                    modifier = Modifier.size(15.dp),
                )
                Text(
                    text = if (showAll) "Collapse" else "Show all $totalLines lines",
                    color = colors.accent,
                    style = type.caption.tabular().copy(fontWeight = FontWeight.Medium),
                )
            }
        }
    }
}

// ---------------------------------------------------------------- GFM Table Card

private fun cellDisplayLength(raw: String): Int =
    ChatMarkdownCache.inlineTokens(raw).sumOf { it.plainText().length }

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MarkdownTableCard(
    headers: List<String>,
    alignments: List<TableAlignment>,
    rows: List<List<String>>,
    isUser: Boolean,
    onOpenUrl: (String) -> Unit,
    onLongPress: (() -> Unit)?,
    searchQuery: String = "",
    isActiveSearchMatch: Boolean = false,
    fadeKey: String = "table",
    fadeSession: StreamingFadeSession? = null,
) {
    val colors = LocalPcColors.current
    val initialRowCount = remember(fadeKey, fadeSession) { rows.size }
    val surfaceBg = if (isUser) colors.bg else colors.surface
    val headerBg = if (isUser) colors.surface else colors.surfaceRaised
    val inlineCodeBg = if (isUser) colors.surface else colors.surfaceRaised
    val hlBg = if (isActiveSearchMatch) colors.accent else colors.accent.copy(alpha = 0.26f)
    val hlFg = if (isActiveSearchMatch) colors.onAccent else colors.text

    val colWidths = remember(headers, rows) {
        headers.mapIndexed { colIdx, header ->
            var maxLen = cellDisplayLength(header)
            for (row in rows) {
                val len = cellDisplayLength(row.getOrElse(colIdx) { "" })
                if (len > maxLen) maxLen = len
            }
            min(220, max(72, ceil(maxLen * 7.8).toInt() + 24)).dp
        }
    }
    val headerAnnotated = remember(headers, colors.text, colors.accent, inlineCodeBg, searchQuery, hlBg, hlFg, onOpenUrl) {
        headers.map { cell ->
            applySearchHighlight(
                source = buildInlineAnnotatedString(
                    raw = cell,
                    textColor = colors.text,
                    accentColor = colors.accent,
                    codeBg = inlineCodeBg,
                    codeFontSize = 11.5.sp,
                    onOpenUrl = onOpenUrl,
                ),
                query = searchQuery,
                highlightBg = hlBg,
                highlightFg = hlFg,
            )
        }
    }
    val rowAnnotated = remember(rows, headers.size, colors.text, colors.accent, inlineCodeBg, searchQuery, hlBg, hlFg, onOpenUrl) {
        rows.map { row ->
            List(headers.size) { colIdx ->
                applySearchHighlight(
                    source = buildInlineAnnotatedString(
                        raw = row.getOrElse(colIdx) { "" },
                        textColor = colors.text,
                        accentColor = colors.accent,
                        codeBg = inlineCodeBg,
                        codeFontSize = 12.sp,
                        onOpenUrl = onOpenUrl,
                    ),
                    query = searchQuery,
                    highlightBg = hlBg,
                    highlightFg = hlFg,
                )
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .streamingFadeAlpha("$fadeKey:card", fadeSession)
            .clip(CodeCardShape)
            .background(surfaceBg)
            .border(0.5.dp, colors.hairline, CodeCardShape),
    ) {
        val tableScrollState = rememberScrollState()
        Column(
            modifier = Modifier
                .pcHorizontalWheelScroll(tableScrollState)
                .horizontalScroll(tableScrollState)
                .combinedClickable(onClick = {}, onLongClick = onLongPress),
        ) {
            // Header row
            Row(
                modifier = Modifier
                    .height(IntrinsicSize.Min)
                    .background(headerBg),
            ) {
                headers.indices.forEach { colIdx ->
                    val align = alignments.getOrElse(colIdx) { TableAlignment.LEFT }
                    if (colIdx > 0) {
                        Box(
                            modifier = Modifier
                                .width(0.5.dp)
                                .fillMaxHeight()
                                .background(colors.hairline),
                        )
                    }
                    Box(
                        modifier = Modifier
                            .width(colWidths[colIdx])
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = headerAnnotated[colIdx],
                            style = TabularNumStyle.copy(
                                fontSize = 13.sp,
                                lineHeight = 19.sp,
                                fontWeight = FontWeight.SemiBold,
                                textAlign = align.toTextAlign(),
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            // Data rows
            rowAnnotated.forEachIndexed { rowIdx, cells ->
                val rowFadeMod = if (fadeSession != null && rowIdx >= initialRowCount) {
                    Modifier.streamingFadeAlpha("$fadeKey:row:$rowIdx", fadeSession)
                } else {
                    Modifier
                }
                HorizontalDivider(
                    color = colors.hairline,
                    thickness = 0.5.dp,
                    modifier = rowFadeMod,
                )
                Row(
                    modifier = Modifier
                        .height(IntrinsicSize.Min)
                        .then(rowFadeMod),
                ) {
                    headers.indices.forEach { colIdx ->
                        val align = alignments.getOrElse(colIdx) { TableAlignment.LEFT }
                        if (colIdx > 0) {
                            Box(
                                modifier = Modifier
                                    .width(0.5.dp)
                                    .fillMaxHeight()
                                    .background(colors.hairline),
                            )
                        }
                        Box(
                            modifier = Modifier
                                .width(colWidths[colIdx])
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                        ) {
                            Text(
                                text = cells[colIdx],
                                style = TabularNumStyle.copy(
                                    fontSize = 13.5.sp,
                                    lineHeight = 20.sp,
                                    fontWeight = FontWeight.Normal,
                                    textAlign = align.toTextAlign(),
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun TableAlignment.toTextAlign(): TextAlign = when (this) {
    TableAlignment.LEFT -> TextAlign.Start
    TableAlignment.CENTER -> TextAlign.Center
    TableAlignment.RIGHT -> TextAlign.End
}

// ---------------------------------------------------------------- Inline Markdown Image Card

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MarkdownImageCard(
    url: String,
    alt: String,
    linkUrl: String?,
    isUser: Boolean,
    resolveAttachmentSource: (String) -> ChatAttachmentSource,
    onPressImage: (PreviewImageItem) -> Unit,
    onLongPress: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val context = LocalContext.current
    var retryNonce by remember(url) { mutableIntStateOf(0) }
    val source = remember(url, retryNonce) { resolveAttachmentSource(url) }
    val displayName = remember(alt, url) { ChatLogic.deriveImageDisplayName(alt, url) }

    var naturalW by remember(url) { mutableIntStateOf(0) }
    var naturalH by remember(url) { mutableIntStateOf(0) }
    var isLoading by remember(url, retryNonce) { mutableStateOf(true) }
    var isFailed by remember(url, retryNonce) { mutableStateOf(false) }

    val imageRequest = remember(source, retryNonce) {
        ImageRequest.Builder(context)
            .data(source.uri)
            .apply {
                if (source.headers.isNotEmpty()) {
                    val h = NetworkHeaders.Builder().apply {
                        source.headers.forEach { (k, v) -> set(k, v) }
                    }.build()
                    httpHeaders(h)
                }
            }
            .crossfade(true)
            .build()
    }

    BoxWithConstraints(modifier = modifier.then(if (isUser) Modifier else Modifier.fillMaxWidth())) {
        val containerDp = maxWidth.value.roundToInt().coerceAtLeast(160)
        val boxSize = remember(naturalW, naturalH, containerDp) {
            ChatLogic.computeInlineImageSize(naturalW, naturalH, containerDp, INLINE_IMAGE_MAX_HEIGHT_DP)
        }
        val surfaceBg = if (isUser) colors.bg else colors.surface

        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .width(boxSize.width.dp)
                .height(if (isFailed) min(boxSize.height, 140).dp else boxSize.height.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(surfaceBg)
                .border(0.5.dp, colors.hairline, RoundedCornerShape(12.dp))
                .pcPointerHand()
                .combinedClickable(
                    onClick = {
                        if (isFailed) {
                            retryNonce += 1
                        } else {
                            onPressImage(
                                PreviewImageItem(
                                    url = url,
                                    name = displayName,
                                    linkUrl = linkUrl,
                                )
                            )
                        }
                    },
                    onLongClick = onLongPress,
                ),
        ) {
            if (isFailed) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.BrokenImage,
                        contentDescription = null,
                        tint = colors.textFaint,
                        modifier = Modifier.size(22.dp),
                    )
                    Text(
                        text = "Tap to retry",
                        color = colors.textFaint,
                        fontSize = 12.sp,
                    )
                }
            } else {
                AsyncImage(
                    model = imageRequest,
                    contentDescription = displayName,
                    contentScale = ContentScale.Fit,
                    onState = { state ->
                        when (state) {
                            is AsyncImagePainter.State.Loading -> {
                                isLoading = true
                                isFailed = false
                            }

                            is AsyncImagePainter.State.Success -> {
                                isLoading = false
                                isFailed = false
                                val img = state.result.image
                                if (img.width > 0 && img.height > 0) {
                                    naturalW = img.width
                                    naturalH = img.height
                                }
                            }

                            is AsyncImagePainter.State.Error -> {
                                isLoading = false
                                isFailed = true
                            }

                            is AsyncImagePainter.State.Empty -> Unit
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
                if (isLoading) {
                    CircularProgressIndicator(
                        color = colors.textFaint,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------- Message Attachments Grid

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MessageAttachmentGrid(
    attachments: List<ChatAttachment>,
    isUser: Boolean,
    resolveAttachmentSource: (String) -> ChatAttachmentSource,
    onPressImage: (PreviewImageItem) -> Unit,
    onLongPress: (() -> Unit)?,
) {
    val colors = LocalPcColors.current
    val context = LocalContext.current
    val images = remember(attachments) { attachments.filter { it.isImage } }
    val videos = remember(attachments) { attachments.filter { it.isVideo } }
    val files = remember(attachments) { attachments.filterNot { it.isImage || it.isVideo } }
    val surfaceBg = if (isUser) colors.bg else colors.surface

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (images.isNotEmpty()) {
            val chunked = images.chunked(2)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (rowImgs in chunked) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (img in rowImgs) {
                            val src = remember(img.url) { resolveAttachmentSource(img.url) }
                            val req = remember(src) {
                                ImageRequest.Builder(context)
                                    .data(src.uri)
                                    .apply {
                                        if (src.headers.isNotEmpty()) {
                                            val h = NetworkHeaders.Builder().apply {
                                                src.headers.forEach { (k, v) -> set(k, v) }
                                            }.build()
                                            httpHeaders(h)
                                        }
                                    }
                                    .crossfade(true)
                                    .build()
                            }
                            val single = images.size == 1
                            val thumbShape = RoundedCornerShape(if (isUser) 11.dp else 12.dp)
                            AsyncImage(
                                model = req,
                                contentDescription = img.name,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .then(
                                        if (single) Modifier.size(width = 220.dp, height = 165.dp)
                                        else Modifier.size(112.dp)
                                    )
                                    .clip(thumbShape)
                                    .background(surfaceBg)
                                    .border(0.5.dp, colors.hairline, thumbShape)
                                    .pcPointerHand()
                                    .combinedClickable(
                                        onClick = {
                                            onPressImage(
                                                PreviewImageItem(
                                                    url = img.url,
                                                    name = img.name,
                                                    mimeType = img.mimeType,
                                                )
                                            )
                                        },
                                        onLongClick = onLongPress,
                                    ),
                            )
                        }
                    }
                }
            }
        }

        for (video in videos) {
            ChatVideoCard(
                video = video,
                surfaceBg = surfaceBg,
                resolveAttachmentSource = resolveAttachmentSource,
                onLongPress = onLongPress,
            )
        }

        for (file in files) {
            ChatFileCard(
                file = file,
                surfaceBg = surfaceBg,
                onLongPress = onLongPress,
            )
        }
    }
}

/**
 * Tappable non-image attachment: tap opens it in a native viewer, the trailing button saves it
 * to Downloads. Long-press keeps the message action menu.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChatFileCard(
    file: ChatAttachment,
    surfaceBg: Color,
    onLongPress: (() -> Unit)?,
) {
    val colors = LocalPcColors.current
    val controller = LocalChatFileController.current
    val downloadProgress = controller?.progressOf(file)
    val busy = downloadProgress != null
    val shape = RoundedCornerShape(12.dp)
    val meta = remember(file.name, file.mimeType, file.sizeBytes) {
        ChatFileFormat.metaLine(file.name, file.mimeType, file.sizeBytes)
    }
    val icon = when (ChatFileFormat.iconKind(file.name, file.mimeType)) {
        ChatFileIconKind.PDF -> Icons.Rounded.PictureAsPdf
        ChatFileIconKind.ARCHIVE -> Icons.Rounded.FolderZip
        ChatFileIconKind.CODE -> Icons.Rounded.Code
        ChatFileIconKind.DOCUMENT -> Icons.Rounded.Description
    }
    Column(
        modifier = Modifier
            .widthIn(min = 220.dp, max = 320.dp)
            .clip(shape)
            .background(surfaceBg)
            .then(
                if (controller != null) {
                    Modifier
                        .pcPointerHand()
                        .combinedClickable(
                            enabled = !busy,
                            onClickLabel = "Open ${file.name}",
                            onClick = { controller.open(file) },
                            onLongClick = onLongPress,
                        )
                } else {
                    Modifier
                }
            ),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        ) {
            Box(contentAlignment = Alignment.Center, modifier = Modifier.size(24.dp)) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = colors.textDim,
                    modifier = Modifier.size(22.dp),
                )
            }
            Column(
                verticalArrangement = Arrangement.spacedBy(1.dp),
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = file.name,
                    color = colors.text,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = downloadProgress?.subtitleLabel() ?: meta,
                    style = TabularNumStyle,
                    color = if (downloadProgress != null) colors.accent else colors.textFaint,
                    fontSize = 12.sp,
                    maxLines = 1,
                )
            }
            if (controller != null) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .pcPointerHand()
                        .clickable(
                            enabled = !busy,
                            onClickLabel = "Save to Downloads",
                            onClick = { controller.saveToDownloads(file) },
                        ),
                ) {
                    if (downloadProgress != null) {
                        val frac = downloadProgress.fraction
                        if (frac != null) {
                            CircularProgressIndicator(
                                progress = { frac.coerceIn(0.04f, 1f) },
                                color = colors.accent,
                                trackColor = colors.meterTrack,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(18.dp),
                            )
                        } else {
                            CircularProgressIndicator(
                                color = colors.accent,
                                trackColor = colors.meterTrack,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Download,
                            contentDescription = "Save to Downloads",
                            tint = colors.textDim,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }
        if (downloadProgress != null) {
            val frac = downloadProgress.fraction
            if (frac != null) {
                LinearProgressIndicator(
                    progress = { frac },
                    color = colors.accent,
                    trackColor = colors.meterTrack,
                    strokeCap = StrokeCap.Butt,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.5.dp),
                )
            } else {
                LinearProgressIndicator(
                    color = colors.accent,
                    trackColor = colors.meterTrack,
                    strokeCap = StrokeCap.Butt,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.5.dp),
                )
            }
        }
    }
}

// ---------------------------------------------------------------- Reply Quote, T3 Thread Chip, OG Link Preview & Footer

@Composable
private fun ReplyQuoteBlock(
    replyRef: ChatReplyRef,
    isUser: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalPcColors.current
    Row(
        modifier = Modifier
            .then(if (isUser) Modifier else Modifier.fillMaxWidth())
            .height(IntrinsicSize.Min)
            .clip(RoundedCornerShape(10.dp))
            .background(if (isUser) colors.bg else colors.surface)
            .then(
                if (!isUser) Modifier.border(0.5.dp, colors.hairline, RoundedCornerShape(10.dp)) else Modifier
            )
            .clickable(onClick = onClick),
    ) {
        Box(
            modifier = Modifier
                .width(2.5.dp)
                .fillMaxHeight()
                .background(colors.accent),
        )
        Column(
            verticalArrangement = Arrangement.spacedBy(1.dp),
            modifier = Modifier
                .weight(1f, fill = !isUser)
                .padding(horizontal = 9.dp, vertical = 6.dp),
        ) {
            Text(
                text = ChatLogic.replySenderLabel(replyRef),
                color = colors.accent,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val cleanReplyText = remember(replyRef.text) {
                MarkdownStripper.stripToSingleLine(replyRef.text).ifBlank { replyRef.text.trim() }
            }
            if (cleanReplyText.isNotBlank()) {
                Text(
                    text = cleanReplyText,
                    color = colors.textDim,
                    fontSize = 12.5.sp,
                    lineHeight = 16.5.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
fun NewMessagesDivider(
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
    ) {
        HorizontalDivider(
            color = colors.accent.copy(alpha = 0.35f),
            thickness = 0.75.dp,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = "New",
            color = colors.accent,
            style = type.micro.copy(fontWeight = FontWeight.SemiBold),
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(colors.accentSoft)
                .padding(horizontal = 9.dp, vertical = 2.dp),
        )
        HorizontalDivider(
            color = colors.accent.copy(alpha = 0.35f),
            thickness = 0.75.dp,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun LinkPreviewCard(
    preview: LinkPreview,
    fallbackUrl: String,
    isUser: Boolean,
    onOpenUrl: (String) -> Unit,
) {
    val colors = LocalPcColors.current
    var imgFailed by remember(preview.image) { mutableStateOf(false) }
    val showImage = !preview.image.isNullOrBlank() && !imgFailed
    if (preview.title.isNullOrBlank() && !showImage) return

    val targetUrl = if (ChatLogic.isHttpUrl(preview.url)) preview.url else fallbackUrl
    val hostLabel = preview.siteName?.takeIf { it.isNotBlank() } ?: preview.domain

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .clip(RoundedCornerShape(12.dp))
            .background(if (isUser) colors.bg else colors.surface)
            .border(0.5.dp, colors.hairline, RoundedCornerShape(12.dp))
            .clickable { onOpenUrl(targetUrl) },
    ) {
        Box(
            modifier = Modifier
                .width(3.dp)
                .fillMaxHeight()
                .background(colors.accent),
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 10.dp, vertical = 9.dp),
        ) {
            Column(
                verticalArrangement = Arrangement.spacedBy(2.dp),
                modifier = Modifier.weight(1f),
            ) {
                if (hostLabel.isNotBlank()) {
                    Text(
                        text = hostLabel,
                        color = colors.textFaint,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (!preview.title.isNullOrBlank()) {
                    Text(
                        text = preview.title,
                        color = colors.text,
                        fontSize = 13.5.sp,
                        lineHeight = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (!preview.description.isNullOrBlank()) {
                    Text(
                        text = preview.description,
                        color = colors.textDim,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (showImage && preview.image != null) {
                AsyncImage(
                    model = preview.image,
                    contentDescription = preview.title ?: hostLabel,
                    contentScale = ContentScale.Crop,
                    onError = { imgFailed = true },
                    modifier = Modifier
                        .size(64.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(colors.surfaceRaised)
                        .border(0.5.dp, colors.hairline, RoundedCornerShape(8.dp)),
                )
            }
        }
    }
}

@Composable
private fun SystemBoundaryRow(
    text: String,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
    ) {
        HorizontalDivider(color = colors.hairline, thickness = 0.5.dp, modifier = Modifier.weight(1f))
        Text(
            text = text,
            color = colors.textFaint,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
        )
        HorizontalDivider(color = colors.hairline, thickness = 0.5.dp, modifier = Modifier.weight(1f))
    }
}
