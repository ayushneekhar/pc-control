package com.neekhar.pccontrol.feature.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.FactCheck
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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

@Immutable
data class ProposedPlanStep(
    val number: Int,
    val title: String,
    val detail: String? = null,
)

@Immutable
data class ParsedProposedPlan(
    val title: String,
    val summary: String? = null,
    val steps: List<ProposedPlanStep>,
    val rawPlanMarkdown: String,
    val beforePlanText: String = "",
    val afterPlanText: String = "",
)

/**
 * Pure parser that detects structured `Proposed Plan` / `Implementation Plan` blocks,
 * `<proposed_plan>` tags, or fenced ```` ```plan ```` blocks inside assistant messages.
 */
object ProposedPlanParser {
    private val XML_PLAN_REGEX = Regex(
        """<proposed_plan>([\s\S]*?)</proposed_plan>""",
        RegexOption.IGNORE_CASE,
    )
    private val FENCED_PLAN_REGEX = Regex(
        """```plan\s*\n([\s\S]*?)```""",
        RegexOption.IGNORE_CASE,
    )
    private val PLAN_HEADING_REGEX = Regex(
        """(?m)^(?:#{1,4}[ \t]+|\*\*)(?:proposed[ \t]+plan|implementation[ \t]+plan|execution[ \t]+plan|action[ \t]+plan|plan[ \t]+of[ \t]+action|step-by-step[ \t]+plan)(?:\*\*)?:?[ \t]*([^\r\n]*)$""",
        RegexOption.IGNORE_CASE,
    )
    private val NUMBERED_STEP_REGEX = Regex("""^\s*(\d+)[.)]\s+(.+)$""")
    private val BULLET_STEP_REGEX = Regex("""^\s*[-*•]\s+(.+)$""")
    private val HEADING_PREFIX_REGEX = Regex("""^#{1,4}\s+""")
    private val BOLD_STEP_REGEX = Regex("""^\*\*(.+?)\*\*\s*(?:[:—–-]\s*(.+))?$""")

    fun detect(text: String): ParsedProposedPlan? {
        val trimmed = text.trim()
        if (trimmed.length < 30 || !trimmed.contains("plan", ignoreCase = true)) return null

        // 1. Explicit <proposed_plan>...</proposed_plan>
        if (trimmed.contains("<proposed_plan>", ignoreCase = true)) {
            XML_PLAN_REGEX.find(trimmed)?.let { m ->
                val inner = m.groupValues[1].trim()
                if (inner.isNotEmpty()) {
                    return buildParsed(
                        title = "Proposed Plan",
                        rawBody = inner,
                        before = trimmed.substring(0, m.range.first).trim(),
                        after = trimmed.substring(m.range.last + 1).trim(),
                    )
                }
            }
        }

        // 2. Explicit ```plan ... ``` block
        if (trimmed.contains("```plan", ignoreCase = true)) {
            FENCED_PLAN_REGEX.find(trimmed)?.let { m ->
                val inner = m.groupValues[1].trim()
                if (inner.isNotEmpty()) {
                    return buildParsed(
                        title = "Proposed Plan",
                        rawBody = inner,
                        before = trimmed.substring(0, m.range.first).trim(),
                        after = trimmed.substring(m.range.last + 1).trim(),
                    )
                }
            }
        }

        // 3. Explicit Markdown heading ("## Proposed Plan", "### Implementation Plan", "**Proposed Plan**")
        PLAN_HEADING_REGEX.find(trimmed)?.let { m ->
            val before = trimmed.substring(0, m.range.first).trim()
            val afterHeading = trimmed.substring(m.range.last + 1).trim()
            if (afterHeading.isEmpty()) return null

            val headingLine = m.value
                .replace(HEADING_PREFIX_REGEX, "")
                .replace("**", "")
                .trim()
                .trimEnd(':')
                .ifBlank { "Proposed Plan" }

            val steps = extractSteps(afterHeading)
            if (steps.size >= 2) {
                return buildParsed(
                    title = headingLine,
                    rawBody = afterHeading,
                    before = before,
                    after = "",
                )
            }
        }

        return null
    }

    private fun buildParsed(
        title: String,
        rawBody: String,
        before: String,
        after: String,
    ): ParsedProposedPlan {
        val steps = extractSteps(rawBody)
        val firstNonListLine = rawBody.lines()
            .map { it.trim() }
            .firstOrNull { line ->
                line.isNotEmpty() &&
                    !line.startsWith("#") &&
                    !NUMBERED_STEP_REGEX.matches(line) &&
                    !BULLET_STEP_REGEX.matches(line)
            }
            ?.takeIf { it.length <= 220 }

        return ParsedProposedPlan(
            title = title,
            summary = firstNonListLine,
            steps = steps,
            rawPlanMarkdown = rawBody,
            beforePlanText = before,
            afterPlanText = after,
        )
    }

    private fun extractSteps(body: String): List<ProposedPlanStep> {
        val steps = mutableListOf<ProposedPlanStep>()
        val hasNumberedFirst = body.contains("\n1.")
        var inFence = false
        for (rawLine in body.lines()) {
            val trimmed = rawLine.trim()
            if (trimmed.startsWith("```")) {
                inFence = !inFence
                continue
            }
            if (inFence) continue

            val numMatch = NUMBERED_STEP_REGEX.matchEntire(rawLine)
            if (numMatch != null) {
                val (stepTitle, stepDetail) = splitStepTitleAndDetail(numMatch.groupValues[2])
                steps.add(
                    ProposedPlanStep(
                        number = steps.size + 1,
                        title = stepTitle,
                        detail = stepDetail,
                    ),
                )
                continue
            }

            // Only collect top-level bullets when we haven't seen numbered steps, or as sub-detail
            if (!rawLine.startsWith("  ") && !rawLine.startsWith("\t")) {
                val bulletMatch = BULLET_STEP_REGEX.matchEntire(rawLine)
                if (bulletMatch != null && !(hasNumberedFirst && steps.isNotEmpty())) {
                    val (stepTitle, stepDetail) = splitStepTitleAndDetail(bulletMatch.groupValues[1])
                    steps.add(
                        ProposedPlanStep(
                            number = steps.size + 1,
                            title = stepTitle,
                            detail = stepDetail,
                        ),
                    )
                }
            }
        }
        return steps.take(12)
    }

    private fun splitStepTitleAndDetail(raw: String): Pair<String, String?> {
        val clean = raw.trim()
        // Pattern: **Step title**: description OR **Step title** — description
        val boldMatch = BOLD_STEP_REGEX.matchEntire(clean)
        if (boldMatch != null) {
            val t = boldMatch.groupValues[1].trim()
            val d = boldMatch.groupValues[2].trim().takeIf { it.isNotEmpty() }
            return t to d
        }
        val cleanedPlain = clean.replace("**", "").replace("`", "")
        val colonIdx = cleanedPlain.indexOf(": ")
        if (colonIdx in 4..60) {
            return cleanedPlain.substring(0, colonIdx).trim() to
                cleanedPlain.substring(colonIdx + 2).trim().takeIf { it.isNotEmpty() }
        }
        return cleanedPlain to null
    }
}

/**
 * Clean collapsible T3-style Proposed Plan card rendered inline on assistant plan responses,
 * featuring 1-tap "Proceed" approval and "Give feedback" reply shortcut.
 */
@Composable
fun ProposedPlanCard(
    messageId: String,
    plan: ParsedProposedPlan,
    showActions: Boolean,
    onProceed: () -> Unit,
    onGiveFeedback: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val haptic = LocalHapticFeedback.current
    var expanded by rememberSaveable(messageId) { mutableStateOf(showActions) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.surface)
            .border(0.5.dp, colors.hairline, RoundedCornerShape(16.dp)),
    ) {
        // Collapsible header row
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier
                .fillMaxWidth()
                .pcHoverHighlight()
                .clickable { expanded = !expanded }
                .padding(horizontal = 14.dp, vertical = 12.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.FactCheck,
                contentDescription = null,
                tint = colors.accent,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = plan.title,
                color = colors.text,
                style = type.cardTitle.copy(fontWeight = FontWeight.SemiBold),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (plan.steps.isNotEmpty()) {
                Text(
                    text = if (plan.steps.size == 1) "1 step" else "${plan.steps.size} steps",
                    color = colors.textDim,
                    style = type.micro.tabular(),
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(colors.surfaceRaised)
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
            Icon(
                imageVector = if (expanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                contentDescription = if (expanded) "Collapse plan" else "Expand plan",
                tint = colors.textDim,
                modifier = Modifier.size(18.dp),
            )
        }

        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                HorizontalDivider(thickness = 0.5.dp, color = colors.hairline)

                Column(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                ) {
                    if (!plan.summary.isNullOrBlank()) {
                        Text(
                            text = plan.summary,
                            color = colors.textDim,
                            style = type.caption,
                        )
                    }

                    if (plan.steps.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            for (step in plan.steps) {
                                Row(
                                    verticalAlignment = Alignment.Top,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Box(
                                        contentAlignment = Alignment.Center,
                                        modifier = Modifier
                                            .padding(top = 1.dp)
                                            .size(20.dp)
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(colors.surfaceRaised),
                                    ) {
                                        Text(
                                            text = "${step.number}",
                                            color = colors.textDim,
                                            style = type.micro.tabular().copy(fontWeight = FontWeight.SemiBold),
                                        )
                                    }
                                    Column(
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Text(
                                            text = step.title,
                                            color = colors.text,
                                            style = type.body.copy(fontWeight = FontWeight.Medium),
                                        )
                                        if (!step.detail.isNullOrBlank()) {
                                            Text(
                                                text = step.detail,
                                                color = colors.textDim,
                                                style = type.caption,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        Text(
                            text = plan.rawPlanMarkdown,
                            color = colors.text,
                            style = type.body,
                        )
                    }
                }
            }
        }

        if (showActions) {
            HorizontalDivider(thickness = 0.5.dp, color = colors.hairline)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(40.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.accent)
                        .pcHoverHighlight()
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onProceed()
                        }
                        .padding(horizontal = 12.dp),
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.PlayArrow,
                                contentDescription = null,
                                tint = colors.onAccent,
                                modifier = Modifier.size(17.dp),
                            )
                            Text(
                                text = "Proceed",
                                color = colors.onAccent,
                                style = type.chip.copy(fontWeight = FontWeight.SemiBold),
                            )
                        }
                    }
                }

                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .height(40.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.surfaceRaised)
                        .pcHoverHighlight()
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onGiveFeedback()
                        }
                        .padding(horizontal = 14.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Edit,
                            contentDescription = null,
                            tint = colors.textDim,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = "Give feedback",
                            color = colors.text,
                            style = type.chip,
                        )
                    }
                }
            }
        }
    }
}
