package com.neekhar.pccontrol.feature.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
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
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.MonoTextStyle
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.pcHorizontalWheelScroll
import com.neekhar.pccontrol.core.ui.pcHoverHighlight
import kotlinx.coroutines.delay
import java.util.Locale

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

/**
 * Live streaming work-log bar with pulsing status dot, per-tool category icon,
 * draw-phase shimmer, live ticking elapsed timer (`14s`), step counter, and expandable step timeline.
 */
@Composable
fun LiveStreamingActivityCard(
    progress: ChatProgress?,
    modifier: Modifier = Modifier,
    busyReason: String? = null,
    busySince: Double? = null,
    backgroundTasks: List<ChatBackgroundTask> = emptyList(),
    onPeekT3Thread: ((T3ThreadPeekTarget) -> Unit)? = null,
    onToggleExpand: ((Boolean) -> Unit)? = null,
    onCopyCommand: ((String) -> Unit)? = null,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    var expanded by remember { mutableStateOf(false) }
    val steps = progress?.steps.orEmpty()
    val latestStep = steps.lastOrNull()
    val currentStep = when {
        steps.isEmpty() && backgroundTasks.isNotEmpty() -> {
            if (backgroundTasks.size == 1) {
                "Waiting on background agent"
            } else {
                "Waiting on ${backgroundTasks.size} background agents"
            }
        }
        steps.isEmpty() && !busyReason.isNullOrBlank() -> busyReason
        else -> ChatLogic.currentProgressStepText(progress)
    }
    val stepAnnotated = remember(currentStep) {
        buildActivityStepAnnotatedString(
            raw = currentStep,
            textColor = null,
            codeColor = Color.Unspecified,
            codeFontSize = 12.5.sp,
        )
    }

    val startedSec = ChatLogic.resolveActivityStartedSec(progress, busySince)

    val transition = rememberInfiniteTransition(label = "activityShimmer")
    val shimmerPhaseState = transition.animateFloat(
        initialValue = -0.4f,
        targetValue = 1.4f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1500, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "shimmerPhase",
    )
    val accentColor = colors.accent
    val shimmerHighlight = colors.text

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
            // Subtle pulsing status dot (draw-phase only)
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .drawBehind {
                        val phase = shimmerPhaseState.value
                        val alpha = 0.65f + 0.35f * (1f - kotlin.math.abs(phase - 0.5f).coerceIn(0f, 1f))
                        drawCircle(color = accentColor.copy(alpha = alpha))
                    },
            )

            if (latestStep != null) {
                Icon(
                    imageVector = iconForStepCategory(latestStep),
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
                    },
            )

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
                    imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = if (expanded) "Hide steps" else "Show steps",
                    tint = colors.textFaint,
                    modifier = Modifier.size(16.dp),
                )
            }
        }

        if (steps.isEmpty() && backgroundTasks.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.surface)
                    .border(0.5.dp, colors.hairline, RoundedCornerShape(12.dp)),
            ) {
                backgroundTasks.forEachIndexed { idx, task ->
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
                                                    label = task.title.ifBlank { "Background agent" },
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
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(colors.accent),
                        )
                        Text(
                            text = task.title.ifBlank { "Background agent" },
                            color = colors.text,
                            style = TextStyle(
                                fontFamily = type.body.fontFamily,
                                fontSize = 13.sp,
                                lineHeight = 18.sp,
                                fontWeight = FontWeight.Medium,
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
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

        AnimatedVisibility(visible = expanded && steps.isNotEmpty()) {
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
    var expanded by remember(messageId) { mutableStateOf(false) }
    val summary = remember(progress) { ChatLogic.formatProgressSummary(progress) } ?: return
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
                .clip(RoundedCornerShape(999.dp))
                .background(colors.surface)
                .border(0.5.dp, colors.hairline, RoundedCornerShape(999.dp))
                .pcHoverHighlight()
                .clickable { expanded = !expanded }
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
                imageVector = if (expanded) Icons.Rounded.ExpandMore else Icons.Rounded.KeyboardArrowRight,
                contentDescription = if (expanded) "Hide work log" else "Show work log",
                tint = colors.textFaint,
                modifier = Modifier.size(15.dp),
            )
        }
        AnimatedVisibility(visible = expanded) {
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
private fun WorkLogStepTimeline(
    steps: List<ChatProgressStep>,
    startedEpochSec: Double = 0.0,
    onCopyCommand: ((String) -> Unit)? = null,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .padding(start = 2.dp),
    ) {
        Box(
            modifier = Modifier
                .width(1.5.dp)
                .fillMaxHeight()
                .background(colors.hairline),
        )
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .weight(1f)
                .padding(start = 10.dp, top = 2.dp, bottom = 2.dp),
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
                                isReasoning -> colors.textFaint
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
                                fontStyle = if (isReasoning) FontStyle.Italic else FontStyle.Normal,
                            ),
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
    var outputExpanded by remember(command, output) { mutableStateOf(defaultExpanded) }
    var justCopied by remember(command) { mutableStateOf(false) }

    LaunchedEffect(justCopied) {
        if (justCopied) {
            delay(1200L)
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
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(colors.surfaceRaised)
                            .clickable {
                                onCopyCommand(cleanCmd)
                                justCopied = true
                            },
                    ) {
                        Icon(
                            imageVector = if (justCopied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                            contentDescription = "Copy command",
                            tint = if (justCopied) colors.accent else colors.textFaint,
                            modifier = Modifier.size(11.dp),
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
