package com.neekhar.pccontrol.feature.chat

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.MonoTextStyle
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.PcStatusDot
import com.neekhar.pccontrol.core.ui.PcMotion
import com.neekhar.pccontrol.core.ui.pcHorizontalWheelScroll
import com.neekhar.pccontrol.core.ui.pcHoverHighlight
import com.neekhar.pccontrol.core.ui.pcPressScale
import com.neekhar.pccontrol.core.ui.rememberReducedMotion
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.roundToInt

internal fun iconForStepCategory(step: ChatProgressStep): ImageVector {
    if (step.isReasoning) return Icons.Rounded.AutoAwesome
    val cat = step.category?.trim()?.lowercase(Locale.US)
    return when (cat) {
        "read" -> Icons.Rounded.Description
        "edit" -> Icons.Rounded.Edit
        "shell" -> Icons.Rounded.Terminal
        "search" -> Icons.Rounded.Search
        "web" -> Icons.Rounded.Public
        "mcp" -> Icons.Rounded.Extension
        else -> {
            val txt = step.displayText.lowercase(Locale.US)
            when {
                txt.startsWith("reading ") -> Icons.Rounded.Description
                txt.startsWith("editing ") || txt.startsWith("writing ") -> Icons.Rounded.Edit
                txt.startsWith("running `") || txt.startsWith("running command") -> Icons.Rounded.Terminal
                txt.startsWith("searching ") || txt.startsWith("finding ") -> Icons.Rounded.Search
                txt.startsWith("web ") || txt.startsWith("fetching web") -> Icons.Rounded.Public
                txt.startsWith("calling ") -> Icons.Rounded.Extension
                else -> Icons.Rounded.Build
            }
        }
    }
}

internal fun formatElapsedMillisCompact(elapsedMs: Long): String {
    if (elapsedMs < 0L) return ""
    if (elapsedMs < 1000L) return "${elapsedMs}ms"
    return ChatLogic.formatProgressDuration(elapsedMs / 1000.0)
}

@Immutable
private data class ActiveStepLabelState(
    val text: String,
    val icon: ImageVector?,
)

/**
 * Live streaming work-log bar with pulsing status dot, per-tool category icon,
 * draw-phase shimmer, live ticking elapsed timer (`14s`), step counter, and expandable step timeline.
 */
@Composable
fun LiveStreamingActivityCard(
    progress: ChatProgress?,
    modifier: Modifier = Modifier,
    busyKind: String? = null,
    busyReason: String? = null,
    busySince: Double? = null,
    backgroundTasks: List<ChatBackgroundTask> = emptyList(),
    onPeekT3Thread: ((T3ThreadPeekTarget) -> Unit)? = null,
    onToggleExpand: ((Boolean) -> Unit)? = null,
    onCopyCommand: ((String) -> Unit)? = null,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val reducedMotion = rememberReducedMotion()
    var expanded by remember { mutableStateOf(false) }
    val steps = progress?.steps.orEmpty()
    val latestStep = steps.lastOrNull()
    val currentStep = ChatLogic.replyingLabel(progress, busyKind, busyReason)
    val activeStepState = remember(currentStep, latestStep) {
        ActiveStepLabelState(
            text = currentStep,
            icon = latestStep?.let { iconForStepCategory(it) },
        )
    }

    val startedSec = ChatLogic.resolveActivityStartedSec(progress, busySince)

    val shimmerPhaseState = if (!reducedMotion) {
        val transition = rememberInfiniteTransition(label = "activityShimmer")
        transition.animateFloat(
            initialValue = -0.4f,
            targetValue = 1.4f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1500, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "shimmerPhase",
        )
    } else {
        null
    }
    val shimmerHighlight = colors.text
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = PcMotion.snappySpec(reducedMotion),
        label = "liveWorkLogChevron",
    )

    Column(
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 32.dp)
                .clip(RoundedCornerShape(8.dp))
                .then(
                    if (steps.isNotEmpty()) {
                        Modifier
                            .pcHoverHighlight()
                            .clickable {
                                val next = !expanded
                                expanded = next
                                onToggleExpand?.invoke(next)
                            }
                    } else {
                        Modifier
                    },
                )
                .padding(vertical = 4.dp),
        ) {
            // Single calm live indicator: small, static, no glow (docs/DESIGN.md).
            PcStatusDot(color = colors.accent, size = 6.dp)

            AnimatedContent(
                targetState = activeStepState,
                transitionSpec = {
                    if (reducedMotion) {
                        ContentTransform(
                            targetContentEnter = EnterTransition.None,
                            initialContentExit = ExitTransition.None,
                            sizeTransform = SizeTransform(clip = true),
                        )
                    } else {
                        ContentTransform(
                            targetContentEnter = slideInVertically(
                                animationSpec = tween(
                                    durationMillis = PcMotion.FadeStandard,
                                    easing = PcMotion.EaseOut,
                                ),
                                initialOffsetY = { (it * 0.45f).roundToInt().coerceAtLeast(1) },
                            ) + fadeIn(
                                animationSpec = tween(
                                    durationMillis = PcMotion.FadeFast,
                                    easing = PcMotion.EaseOut,
                                ),
                            ),
                            initialContentExit = slideOutVertically(
                                animationSpec = tween(
                                    durationMillis = PcMotion.FadeFast,
                                    easing = PcMotion.EaseIn,
                                ),
                                targetOffsetY = { -(it * 0.45f).roundToInt().coerceAtLeast(1) },
                            ) + fadeOut(
                                animationSpec = tween(
                                    durationMillis = PcMotion.FadeFast,
                                    easing = PcMotion.EaseIn,
                                ),
                            ),
                            sizeTransform = SizeTransform(clip = true),
                        )
                    }
                },
                contentAlignment = Alignment.CenterStart,
                label = "activeWorkLogStepLabel",
                modifier = Modifier.weight(1f, fill = false),
            ) { target ->
                val stepAnnotated = remember(target.text) {
                    buildActivityStepAnnotatedString(
                        raw = target.text,
                        textColor = null,
                        codeColor = Color.Unspecified,
                        codeFontSize = 12.5.sp,
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    if (target.icon != null) {
                        Icon(
                            imageVector = target.icon,
                            contentDescription = null,
                            tint = colors.textDim,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                    Text(
                        text = stepAnnotated,
                        color = colors.textDim,
                        style = TextStyle(
                            fontFamily = type.body.fontFamily,
                            fontSize = 14.sp,
                            lineHeight = 20.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .then(
                                if (shimmerPhaseState != null) {
                                    Modifier
                                        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                                        .drawWithContent {
                                            drawContent()
                                            val phase = shimmerPhaseState.value
                                            val w = size.width.coerceAtLeast(120f)
                                            val center = phase * w
                                            val half = (w * 0.32f).coerceAtLeast(64f)
                                            drawRect(
                                                brush = Brush.horizontalGradient(
                                                    colors = listOf(Color.Transparent, shimmerHighlight, Color.Transparent),
                                                    startX = center - half,
                                                    endX = center + half,
                                                ),
                                                blendMode = BlendMode.SrcAtop,
                                            )
                                        }
                                } else {
                                    Modifier
                                },
                            ),
                    )
                }
            }

            LiveElapsedTimerText(startedSec = startedSec)

            if (steps.isNotEmpty()) {
                Text(
                    text = "${steps.size}",
                    style = type.micro.tabular(),
                    color = colors.textFaint,
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(colors.surfaceRaised)
                        .padding(horizontal = 7.dp, vertical = 1.dp),
                )
                Icon(
                    imageVector = Icons.Rounded.ExpandMore,
                    contentDescription = if (expanded) "Hide steps" else "Show steps",
                    tint = colors.textFaint,
                    modifier = Modifier
                        .size(16.dp)
                        .graphicsLayer { rotationZ = chevronRotation },
                )
            }
        }

        // Live compact scrollable thinking trace (full text, no ellipsis cutoff) while collapsed
        if (!expanded && latestStep != null && latestStep.isReasoning) {
            val liveReasoningText = latestStep.fullDisplayText
            if (liveReasoningText.isNotBlank()) {
                ScrollableThinkingTraceBox(
                    text = liveReasoningText,
                    autoFollowBottom = true,
                    maxHeightDp = 76.dp,
                    containerColor = colors.surface,
                )
            }
        }

        // Background tasks stay listed while the main agent is also streaming its own steps.
        if (backgroundTasks.isNotEmpty()) {
            BackgroundTaskList(tasks = backgroundTasks, onPeekT3Thread = onPeekT3Thread)
        }

        WorkLogExpandVisibility(
            visible = expanded && steps.isNotEmpty(),
            label = "liveWorkLogSteps",
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.surface)
                    .border(0.5.dp, colors.hairline, RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                WorkLogStepTimeline(
                    steps = steps,
                    startedEpochSec = progress?.started ?: 0.0,
                    onCopyCommand = onCopyCommand,
                )
            }
        }
    }
}

/**
 * Quiet card for a finished reply whose background agents, commands or timers are still going:
 * a static header and the tasks. No live dot, shimmer or work log, since nothing is being written.
 */
@Composable
fun BackgroundWorkCard(
    tasks: List<ChatBackgroundTask>,
    modifier: Modifier = Modifier,
    busySince: Double? = null,
    onPeekT3Thread: ((T3ThreadPeekTarget) -> Unit)? = null,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    Column(
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 32.dp)
                .padding(vertical = 4.dp),
        ) {
            Text(
                text = ChatLogic.backgroundWaitLabel(tasks),
                color = colors.textDim,
                style = TextStyle(
                    fontFamily = type.body.fontFamily,
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    fontWeight = FontWeight.Medium,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            LiveElapsedTimerText(startedSec = ChatLogic.resolveActivityStartedSec(null, busySince))
        }
        if (tasks.isNotEmpty()) {
            BackgroundTaskList(tasks = tasks, onPeekT3Thread = onPeekT3Thread)
        }
    }
}

@Composable
private fun BackgroundTaskList(
    tasks: List<ChatBackgroundTask>,
    onPeekT3Thread: ((T3ThreadPeekTarget) -> Unit)?,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(colors.surface)
            .border(0.5.dp, colors.hairline, RoundedCornerShape(12.dp)),
    ) {
        tasks.forEachIndexed { idx, task ->
            if (idx > 0) {
                HorizontalDivider(thickness = 0.5.dp, color = colors.hairline)
            }
            val tid = task.threadId?.takeIf { it.isNotBlank() }
            val canPeek = tid != null && onPeekT3Thread != null
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 38.dp)
                    .then(
                        if (canPeek) {
                            Modifier
                                .pcHoverHighlight()
                                .clickable {
                                    onPeekT3Thread.invoke(
                                        T3ThreadPeekTarget(
                                            label = ChatLogic.backgroundTaskTitle(task),
                                            url = task.link.orEmpty(),
                                            threadId = tid,
                                        ),
                                    )
                                }
                        } else {
                            Modifier
                        },
                    )
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                val needsInput = task.status == "needs_input"
                Column(
                    verticalArrangement = Arrangement.spacedBy(1.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = ChatLogic.backgroundTaskTitle(task),
                        color = colors.text,
                        style = TextStyle(
                            fontFamily = type.body.fontFamily,
                            fontSize = 13.sp,
                            lineHeight = 18.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val subtitle = ChatLogic.backgroundTaskSubtitle(task)
                    if (subtitle != null) {
                        Text(
                            text = subtitle,
                            color = if (needsInput) colors.warn else colors.textFaint,
                            style = type.micro,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                val modelLabel = task.model?.trim()?.takeIf { it.isNotEmpty() }
                if (modelLabel != null) {
                    Text(
                        text = modelLabel,
                        style = type.micro,
                        color = colors.textFaint,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(colors.surfaceRaised)
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                    )
                }
                if (tid != null) {
                    Icon(
                        imageVector = Icons.Rounded.ChevronRight,
                        contentDescription = "Open background agent",
                        tint = colors.textFaint,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

/**
 * Isolated leaf composable for the 1s ticking elapsed duration so timer ticks never recompose
 * the shimmer text, background task list, or expanded step timeline in [LiveStreamingActivityCard].
 */
@Composable
private fun LiveElapsedTimerText(startedSec: Double) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    var elapsedSec by remember(startedSec) {
        val init = if (startedSec > 0.0) {
            ((System.currentTimeMillis() / 1000.0) - startedSec).toLong().coerceAtLeast(0L)
        } else {
            0L
        }
        mutableLongStateOf(init)
    }
    LaunchedEffect(startedSec) {
        val anchorMs = if (startedSec > 0.0) (startedSec * 1000.0).toLong() else System.currentTimeMillis()
        while (true) {
            elapsedSec = ((System.currentTimeMillis() - anchorMs) / 1000L).coerceAtLeast(0L)
            delay(1000L)
        }
    }
    if (elapsedSec > 0L) {
        Text(
            text = ChatLogic.formatProgressDuration(elapsedSec.toDouble()),
            style = type.micro.tabular(),
            color = colors.textFaint,
            maxLines = 1,
        )
    }
}

/**
 * Completed grouped work-log summary pill that expands into a structured step timeline
 * with per-tool category icons, elapsed timings, and formatted shell command blocks.
 */
@Composable
fun CompletedProgressBlock(
    messageId: String,
    progress: ChatProgress,
    onCopyCommand: ((String) -> Unit)? = null,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val reducedMotion = rememberReducedMotion()
    var expanded by remember(messageId) { mutableStateOf(false) }
    val summary = remember(progress) { ChatLogic.formatProgressSummary(progress) } ?: return
    val pillInteraction = remember { MutableInteractionSource() }
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = PcMotion.snappySpec(reducedMotion),
        label = "completedWorkLogChevron",
    )
    val distinctIcons = remember(progress.steps) {
        val seen = LinkedHashSet<ImageVector>()
        for (step in progress.steps) {
            if (step.isTool) {
                seen.add(iconForStepCategory(step))
                if (seen.size >= 3) break
            }
        }
        if (seen.isEmpty()) {
            seen.add(
                if ((progress.toolCount ?: 0) > 0) Icons.Rounded.Build else Icons.Rounded.AutoAwesome,
            )
        }
        seen.toList()
    }
    val hasErrorStep = remember(progress.steps) {
        progress.steps.any { it.status.equals("error", ignoreCase = true) }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier
                .pcPressScale(interactionSource = pillInteraction, pressedScale = 0.97f)
                .clip(RoundedCornerShape(999.dp))
                .background(colors.surface)
                .border(0.5.dp, colors.hairline, RoundedCornerShape(999.dp))
                .pcHoverHighlight()
                .clickable(
                    interactionSource = pillInteraction,
                    indication = ripple(),
                ) { expanded = !expanded }
                .padding(start = 10.dp, end = 8.dp, top = 5.dp, bottom = 5.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                for (icon in distinctIcons) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = if (hasErrorStep) colors.warn else colors.textDim,
                        modifier = Modifier.size(13.dp),
                    )
                }
            }
            Text(
                text = summary,
                style = type.caption.tabular().copy(fontWeight = FontWeight.Medium),
                color = colors.textDim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Icon(
                imageVector = Icons.Rounded.KeyboardArrowRight,
                contentDescription = if (expanded) "Hide work log" else "Show work log",
                tint = colors.textFaint,
                modifier = Modifier
                    .size(15.dp)
                    .graphicsLayer { rotationZ = chevronRotation },
            )
        }
        WorkLogExpandVisibility(
            visible = expanded,
            label = "completedWorkLogSteps",
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.surface)
                    .border(0.5.dp, colors.hairline, RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                WorkLogStepTimeline(
                    steps = progress.steps,
                    startedEpochSec = progress.started,
                    onCopyCommand = onCopyCommand,
                )
            }
        }
    }
}

@Composable
private fun ScrollableThinkingTraceBox(
    text: String,
    autoFollowBottom: Boolean,
    maxHeightDp: Dp = 80.dp,
    containerColor: Color,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val scrollState = rememberScrollState()
    var pinnedToBottom by remember(autoFollowBottom) { mutableStateOf(autoFollowBottom) }

    LaunchedEffect(scrollState.isScrollInProgress, scrollState.value) {
        if (scrollState.isScrollInProgress) {
            val distFromBottom = (scrollState.maxValue - scrollState.value).coerceAtLeast(0)
            pinnedToBottom = distFromBottom <= 32
        }
    }
    LaunchedEffect(text, scrollState.maxValue, autoFollowBottom) {
        if (autoFollowBottom && pinnedToBottom && scrollState.maxValue > 0) {
            scrollState.scrollTo(scrollState.maxValue)
        }
    }

    val annotated = remember(text, colors.textDim, colors.text) {
        buildActivityStepAnnotatedString(
            raw = text,
            textColor = colors.textDim,
            codeColor = colors.text.copy(alpha = 0.88f),
            codeFontSize = 11.5.sp,
        )
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(containerColor)
            .border(0.5.dp, colors.hairline, RoundedCornerShape(10.dp))
            .heightIn(max = maxHeightDp)
            .verticalScroll(scrollState)
            .padding(horizontal = 10.dp, vertical = 7.dp),
    ) {
        Text(
            text = annotated,
            style = type.caption.copy(
                lineHeight = 19.sp,
                fontStyle = FontStyle.Italic,
            ),
            maxLines = Int.MAX_VALUE,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun WorkLogStepTimeline(
    steps: List<ChatProgressStep>,
    startedEpochSec: Double = 0.0,
    onCopyCommand: ((String) -> Unit)? = null,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val railColor = colors.hairline
    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 2.dp)
            .drawBehind {
                val strokePx = 1.5.dp.toPx()
                drawRect(
                    color = railColor,
                    topLeft = Offset(0f, 0f),
                    size = Size(strokePx, size.height),
                )
            }
            .padding(start = 11.5.dp, top = 2.dp, bottom = 2.dp),
    ) {
        steps.forEachIndexed { idx, step ->
            val isReasoning = step.isReasoning
            val isError = step.status.equals("error", ignoreCase = true)
            val isRunning = step.status.equals("running", ignoreCase = true)
            val stepTextColor = when {
                isError -> colors.bad
                isReasoning -> colors.textFaint
                else -> colors.textDim
            }
            val stepCodeColor = colors.text.copy(alpha = 0.85f)
            val stepAnnotated = remember(step.displayText, stepTextColor, stepCodeColor) {
                buildActivityStepAnnotatedString(
                    raw = step.displayText,
                    textColor = stepTextColor,
                    codeColor = stepCodeColor,
                    codeFontSize = 11.5.sp,
                )
            }
            val timingLabel = remember(step.elapsedMs, step.t, step.startedAt, startedEpochSec) {
                val ms = step.elapsedMs
                if (ms != null && ms > 0L) {
                    formatElapsedMillisCompact(ms)
                } else {
                    ChatLogic.formatStepRelativeTime(step.startedAt ?: step.t, startedEpochSec)
                }
            }
            val hasShellDetails = !step.command.isNullOrBlank() || !step.output.isNullOrBlank()

            Column(
                verticalArrangement = Arrangement.spacedBy(5.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (isReasoning) {
                    Row(
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(
                            imageVector = if (isError) Icons.Rounded.ErrorOutline else iconForStepCategory(step),
                            contentDescription = null,
                            tint = when {
                                isError -> colors.bad
                                isRunning -> colors.accent
                                else -> colors.textFaint
                            },
                            modifier = Modifier
                                .padding(top = 8.dp)
                                .size(13.dp),
                        )
                        ScrollableThinkingTraceBox(
                            text = step.fullDisplayText,
                            autoFollowBottom = isRunning,
                            maxHeightDp = 84.dp,
                            containerColor = colors.bg,
                            modifier = Modifier.weight(1f),
                        )
                        if (!timingLabel.isNullOrBlank()) {
                            Text(
                                text = timingLabel,
                                style = type.micro.tabular(),
                                color = colors.textFaint,
                                modifier = Modifier.padding(top = 8.dp),
                            )
                        }
                    }
                } else {
                    Row(
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(
                            imageVector = if (isError) Icons.Rounded.ErrorOutline else iconForStepCategory(step),
                            contentDescription = null,
                            tint = when {
                                isError -> colors.bad
                                isRunning -> colors.accent
                                step.isTool -> colors.textDim
                                else -> colors.textFaint
                            },
                            modifier = Modifier
                                .padding(top = 3.dp)
                                .size(13.dp),
                        )
                        Text(
                            text = stepAnnotated,
                            style = type.caption.copy(
                                lineHeight = 19.sp,
                                fontStyle = FontStyle.Normal,
                            ),
                            maxLines = Int.MAX_VALUE,
                            modifier = Modifier.weight(1f),
                        )
                        if (!timingLabel.isNullOrBlank()) {
                            Text(
                                text = timingLabel,
                                style = type.micro.tabular(),
                                color = colors.textFaint,
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        }
                    }
                }

                if (hasShellDetails) {
                    ShellCommandBlock(
                        command = step.command,
                        output = step.output,
                        isError = isError,
                        defaultExpanded = idx == steps.lastIndex && isError,
                        onCopyCommand = onCopyCommand,
                    )
                }
            }
        }
    }
}

/**
 * Compact dark terminal card rendered inside expanded work-log steps when shell command or
 * tool output metadata is available.
 */
@Composable
fun ShellCommandBlock(
    command: String?,
    output: String?,
    isError: Boolean = false,
    defaultExpanded: Boolean = false,
    onCopyCommand: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val reducedMotion = rememberReducedMotion()
    var outputExpanded by remember(command, output) { mutableStateOf(defaultExpanded) }
    var justCopied by remember(command) { mutableStateOf(false) }
    var copyNonce by remember(command) { mutableIntStateOf(0) }

    LaunchedEffect(copyNonce) {
        if (copyNonce > 0) {
            justCopied = true
            delay(ChatMotionDefaults.CODE_COPY_RESET_MS)
            justCopied = false
        }
    }

    val cleanCmd = command?.trim().orEmpty()
    val cleanOut = output?.trim().orEmpty()
    if (cleanCmd.isEmpty() && cleanOut.isEmpty()) return

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 20.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(colors.bg)
            .border(
                width = 0.5.dp,
                color = if (isError) colors.bad.copy(alpha = 0.45f) else colors.hairline,
                shape = RoundedCornerShape(8.dp),
            ),
    ) {
        if (cleanCmd.isNotEmpty()) {
            val cmdScroll = rememberScrollState()
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 8.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .pcHorizontalWheelScroll(cmdScroll)
                        .horizontalScroll(cmdScroll),
                ) {
                    Text(
                        text = "$ ",
                        color = colors.accent,
                        style = MonoTextStyle.copy(fontSize = 11.5.sp, lineHeight = 16.sp),
                    )
                    Text(
                        text = cleanCmd,
                        color = colors.text,
                        style = MonoTextStyle.copy(fontSize = 11.5.sp, lineHeight = 16.sp),
                    )
                }

                if (onCopyCommand != null) {
                    val copyInteraction = remember { MutableInteractionSource() }
                    val copyBg by animateColorAsState(
                        targetValue = if (justCopied) colors.accentSoft else colors.surfaceRaised,
                        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                        label = "shellCopyBg",
                    )
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(22.dp)
                            .pcPressScale(interactionSource = copyInteraction, pressedScale = 0.92f)
                            .clip(CircleShape)
                            .background(copyBg)
                            .clickable(
                                interactionSource = copyInteraction,
                                indication = ripple(),
                            ) {
                                onCopyCommand(cleanCmd)
                                copyNonce += 1
                            },
                    ) {
                        CopyCheckmarkIcon(
                            copied = justCopied,
                            copyTint = colors.textFaint,
                            copiedTint = colors.accent,
                            iconSize = 11.dp,
                            copyContentDescription = "Copy command",
                            copiedContentDescription = "Copied command",
                            label = "shellCopyMorph",
                        )
                    }
                }
            }
        }

        if (cleanOut.isNotEmpty()) {
            if (cleanCmd.isNotEmpty()) {
                HorizontalDivider(color = colors.hairline, thickness = 0.5.dp)
            }
            val lines = remember(cleanOut) { cleanOut.split('\n') }
            val isLong = lines.size > 4 || cleanOut.length > 260
            val shownOut = if (!isLong || outputExpanded) {
                cleanOut
            } else {
                lines.take(4).joinToString("\n").take(260) + "…"
            }
            val outScroll = rememberScrollState()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize(animationSpec = PcMotion.gentleSpec(reducedMotion))
                    .then(
                        if (isLong) Modifier.clickable { outputExpanded = !outputExpanded } else Modifier,
                    )
                    .padding(horizontal = 8.dp, vertical = 6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .pcHorizontalWheelScroll(outScroll)
                        .horizontalScroll(outScroll),
                ) {
                    Text(
                        text = shownOut,
                        color = if (isError) colors.bad else colors.textDim,
                        style = MonoTextStyle.copy(fontSize = 11.sp, lineHeight = 15.5.sp),
                    )
                }
                if (isLong) {
                    Text(
                        text = if (outputExpanded) "Collapse output" else "Show full output (${lines.size} lines)",
                        color = colors.accent,
                        style = type.micro.tabular().copy(fontWeight = FontWeight.Medium),
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        }
    }
}

internal fun buildActivityStepAnnotatedString(
    raw: String,
    textColor: Color?,
    codeColor: Color,
    codeFontSize: TextUnit,
): AnnotatedString {
    val tokens = ChatLogic.parseActivityStepTokens(raw)
    return buildAnnotatedString {
        if (textColor != null) {
            withStyle(SpanStyle(color = textColor)) {
                appendInlineTokens(
                    tokens = tokens,
                    accentColor = textColor,
                    codeBg = Color.Transparent,
                    codeColor = codeColor,
                    codeFontSize = codeFontSize,
                    onOpenUrl = {},
                )
            }
        } else {
            appendInlineTokens(
                tokens = tokens,
                accentColor = Color.Unspecified,
                codeBg = Color.Transparent,
                codeColor = codeColor,
                codeFontSize = codeFontSize,
                onOpenUrl = {},
            )
        }
    }
}
