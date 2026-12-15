package com.neekhar.pccontrol.feature.chat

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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.pcHoverHighlight
import com.neekhar.pccontrol.feature.agent.AgentUsageAccount
import com.neekhar.pccontrol.feature.agent.AgentUsageResponse
import com.neekhar.pccontrol.feature.agent.AgentUsageWindow
import com.neekhar.pccontrol.feature.agent.FormatResetTime
import java.time.Instant
import kotlin.math.roundToInt

/**
 * Pure quota resolver for the currently active chat engine / Antigravity instance.
 */
object QuotaStatusResolver {
    private const val NEAR_LIMIT_USED_PCT = 90
    private const val AT_LIMIT_USED_PCT = 98

    private data class WindowReading(
        val usedPct: Double,
        val remainingPct: Double,
        val shortLabel: String,
        val resetsIn: String?,
    )

    private fun readWindow(win: AgentUsageWindow?, shortLabel: String, nowMs: Long): WindowReading? {
        if (win == null) return null
        val remaining = when {
            win.remainingPct != null && !win.remainingPct.isNaN() -> win.remainingPct.coerceIn(0.0, 100.0)
            win.usedPct != null && !win.usedPct.isNaN() -> (100.0 - win.usedPct).coerceIn(0.0, 100.0)
            else -> return null
        }
        val used = if (win.usedPct != null && !win.usedPct.isNaN()) {
            win.usedPct.coerceIn(0.0, 100.0)
        } else {
            (100.0 - remaining).coerceIn(0.0, 100.0)
        }
        val resetsInMs = FormatResetTime.parseIsoInstant(win.resetsAt)?.let { parsed ->
            val diff = parsed.toEpochMilli() - nowMs
            if (diff > 0L) diff else null
        } ?: win.refreshesIn?.takeIf { it.isNotBlank() }?.let { FormatResetTime.parseDurationMs(it) }
        val countdown = resetsInMs?.takeIf { it > 0L }?.let { FormatResetTime.formatCompactDuration(it) }
        return WindowReading(
            usedPct = used,
            remainingPct = remaining,
            shortLabel = shortLabel,
            resetsIn = countdown,
        )
    }

    private fun constrainingWindow(account: AgentUsageAccount, nowMs: Long): WindowReading? {
        if (!account.signedIn || !account.error.isNullOrBlank()) return null
        val w5 = readWindow(account.fiveHour, "5h", nowMs)
        val w7 = readWindow(account.weekly, "wk", nowMs)
        val wMo = readWindow(account.monthly, "mo", nowMs)
        return listOfNotNull(w5, w7, wMo).maxByOrNull { it.usedPct }
    }

    fun resolve(
        engine: String,
        settings: ChatAgentSettings?,
        usage: AgentUsageResponse?,
        now: Instant = Instant.now(),
    ): ActiveQuotaStatus? {
        if (usage == null || usage.accounts.isEmpty()) return null
        val nowMs = now.toEpochMilli()
        val normEngine = ChatEngines.normalize(engine)
        val activeInstanceId = when (normEngine) {
            ChatEngines.GEMINI -> settings?.gemini?.instanceId?.trim()?.takeIf { it.isNotEmpty() }
            ChatEngines.KIRO -> settings?.kiro?.instanceId?.trim()?.takeIf { it.isNotEmpty() }
            ChatEngines.CODEX -> settings?.codex?.instanceId?.trim()?.takeIf { it.isNotEmpty() }
            else -> null
        }

        val targetHarness = when (normEngine) {
            ChatEngines.GEMINI -> "gemini"
            ChatEngines.KIRO -> "kiro"
            ChatEngines.CODEX -> "codex"
            else -> "claude"
        }
        val matchingHarnessAccounts = usage.accounts.filter {
            it.harness.equals(targetHarness, ignoreCase = true)
        }
        if (matchingHarnessAccounts.isEmpty()) return null

        val activeAccount = if (activeInstanceId != null) {
            matchingHarnessAccounts.firstOrNull { it.id.equals(activeInstanceId, ignoreCase = true) }
                ?: matchingHarnessAccounts.firstOrNull { it.signedIn }
                ?: matchingHarnessAccounts.first()
        } else {
            matchingHarnessAccounts.firstOrNull { it.signedIn } ?: matchingHarnessAccounts.first()
        }

        val activeReading = constrainingWindow(activeAccount, nowMs) ?: return null
        val usedInt = activeReading.usedPct.roundToInt().coerceIn(0, 100)
        val remInt = activeReading.remainingPct.roundToInt().coerceIn(0, 100)
        val isNear = usedInt >= NEAR_LIMIT_USED_PCT
        val isAt = usedInt >= AT_LIMIT_USED_PCT

        val suggested = if (isNear) {
            findBestSwitchTarget(
                normEngine = normEngine,
                activeAccount = activeAccount,
                usage = usage,
                settings = settings,
                nowMs = nowMs,
            )
        } else {
            null
        }

        val friendlyLabel = activeAccount.label.takeIf { it.isNotBlank() }
            ?: when (normEngine) {
                ChatEngines.GEMINI -> "Antigravity"
                ChatEngines.KIRO -> "Kiro"
                ChatEngines.CODEX -> "Codex"
                else -> "Claude"
            }

        return ActiveQuotaStatus(
            activeLabel = friendlyLabel,
            usedPct = usedInt,
            remainingPct = remInt,
            windowShortLabel = activeReading.shortLabel,
            resetsIn = activeReading.resetsIn,
            isNearLimit = isNear,
            isAtLimit = isAt,
            suggestedSwitch = suggested,
        )
    }

    private fun findBestSwitchTarget(
        normEngine: String,
        activeAccount: AgentUsageAccount,
        usage: AgentUsageResponse,
        settings: ChatAgentSettings?,
        nowMs: Long,
    ): SuggestedInstanceSwitch? {
        // 1. Prefer another signed-in instance of the SAME harness with better headroom (<90% used)
        if (normEngine == ChatEngines.GEMINI) {
            val configuredIds = settings?.gemini?.instances
                ?.filter { it.signedIn }
                ?.map { it.id }
                ?.toSet()
                .orEmpty()
            val geminiCandidates = usage.accounts
                .filter { acc ->
                    acc.harness.equals("gemini", ignoreCase = true) &&
                        !acc.id.equals(activeAccount.id, ignoreCase = true) &&
                        acc.signedIn &&
                        (configuredIds.isEmpty() || acc.id in configuredIds)
                }
                .mapNotNull { acc ->
                    val r = constrainingWindow(acc, nowMs) ?: return@mapNotNull null
                    acc to r
                }
                .filter { (_, r) -> r.usedPct < NEAR_LIMIT_USED_PCT }
                .sortedByDescending { (_, r) -> r.remainingPct }

            geminiCandidates.firstOrNull()?.let { (bestAcc, reading) ->
                val instLabel = settings?.gemini?.instances
                    ?.firstOrNull { it.id.equals(bestAcc.id, ignoreCase = true) }
                    ?.label
                    ?: bestAcc.label
                return SuggestedInstanceSwitch(
                    targetEngine = ChatEngines.GEMINI,
                    targetInstanceId = bestAcc.id,
                    targetLabel = instLabel.ifBlank { bestAcc.id },
                    targetRemainingPct = reading.remainingPct.roundToInt(),
                )
            }
        } else if (normEngine == ChatEngines.KIRO) {
            val configuredIds = settings?.kiro?.instances
                ?.filter { it.signedIn }
                ?.map { it.id }
                ?.toSet()
                .orEmpty()
            val kiroCandidates = usage.accounts
                .filter { acc ->
                    acc.harness.equals("kiro", ignoreCase = true) &&
                        !acc.id.equals(activeAccount.id, ignoreCase = true) &&
                        acc.signedIn &&
                        (configuredIds.isEmpty() || acc.id in configuredIds)
                }
                .mapNotNull { acc ->
                    val r = constrainingWindow(acc, nowMs) ?: return@mapNotNull null
                    acc to r
                }
                .filter { (_, r) -> r.usedPct < NEAR_LIMIT_USED_PCT }
                .sortedByDescending { (_, r) -> r.remainingPct }

            kiroCandidates.firstOrNull()?.let { (bestAcc, reading) ->
                val instLabel = settings?.kiro?.instances
                    ?.firstOrNull { it.id.equals(bestAcc.id, ignoreCase = true) }
                    ?.label
                    ?: bestAcc.label
                return SuggestedInstanceSwitch(
                    targetEngine = ChatEngines.KIRO,
                    targetInstanceId = bestAcc.id,
                    targetLabel = instLabel.ifBlank { bestAcc.id },
                    targetRemainingPct = reading.remainingPct.roundToInt(),
                )
            }
        } else if (normEngine == ChatEngines.CODEX) {
            val configuredIds = settings?.codex?.instances
                ?.filter { it.signedIn }
                ?.map { it.id }
                ?.toSet()
                .orEmpty()
            val codexCandidates = usage.accounts
                .filter { acc ->
                    acc.harness.equals("codex", ignoreCase = true) &&
                        !acc.id.equals(activeAccount.id, ignoreCase = true) &&
                        acc.signedIn &&
                        (configuredIds.isEmpty() || acc.id in configuredIds)
                }
                .mapNotNull { acc ->
                    val r = constrainingWindow(acc, nowMs) ?: return@mapNotNull null
                    acc to r
                }
                .filter { (_, r) -> r.usedPct < NEAR_LIMIT_USED_PCT }
                .sortedByDescending { (_, r) -> r.remainingPct }

            codexCandidates.firstOrNull()?.let { (bestAcc, reading) ->
                val instLabel = settings?.codex?.instances
                    ?.firstOrNull { it.id.equals(bestAcc.id, ignoreCase = true) }
                    ?.label
                    ?: bestAcc.label
                return SuggestedInstanceSwitch(
                    targetEngine = ChatEngines.CODEX,
                    targetInstanceId = bestAcc.id,
                    targetLabel = instLabel.ifBlank { bestAcc.id },
                    targetRemainingPct = reading.remainingPct.roundToInt(),
                )
            }
        }

        // 2. Otherwise check alternate engines
        val alternateSpecs = when (normEngine) {
            ChatEngines.GEMINI -> listOf(
                "claude" to ChatEngines.CLAUDE,
                "codex" to ChatEngines.CODEX,
                "kiro" to ChatEngines.KIRO,
            )
            ChatEngines.KIRO -> listOf(
                "claude" to ChatEngines.CLAUDE,
                "gemini" to ChatEngines.GEMINI,
                "codex" to ChatEngines.CODEX,
            )
            ChatEngines.CODEX -> listOf(
                "claude" to ChatEngines.CLAUDE,
                "gemini" to ChatEngines.GEMINI,
                "kiro" to ChatEngines.KIRO,
            )
            else -> listOf(
                "gemini" to ChatEngines.GEMINI,
                "codex" to ChatEngines.CODEX,
                "kiro" to ChatEngines.KIRO,
            )
        }
        for ((altHarness, altEngine) in alternateSpecs) {
            val altCandidates = usage.accounts
                .filter { it.harness.equals(altHarness, ignoreCase = true) && it.signedIn }
                .mapNotNull { acc ->
                    val r = constrainingWindow(acc, nowMs) ?: return@mapNotNull null
                    acc to r
                }
                .filter { (_, r) -> r.usedPct < NEAR_LIMIT_USED_PCT }
                .sortedByDescending { (_, r) -> r.remainingPct }

            altCandidates.firstOrNull()?.let { (bestAcc, reading) ->
                return SuggestedInstanceSwitch(
                    targetEngine = altEngine,
                    targetInstanceId = if (altEngine != ChatEngines.CLAUDE) bestAcc.id else null,
                    targetLabel = bestAcc.label.ifBlank {
                        when (altEngine) {
                            ChatEngines.CLAUDE -> "Claude"
                            ChatEngines.KIRO -> "Kiro"
                            ChatEngines.CODEX -> "Codex"
                            else -> "Antigravity"
                        }
                    },
                    targetRemainingPct = reading.remainingPct.roundToInt(),
                )
            }
        }
        return null
    }
}

/**
 * Formats the concise inline label shown inside [ComposerQuotaPill], e.g.
 * "70% wk", "98% 5h", "88% mo", or "18% wk · 14h" when utilization is >= 75%.
 */
internal fun formatQuotaPillLabel(quota: ActiveQuotaStatus): String = buildString {
    append("${quota.remainingPct}%")
    val win = quota.windowShortLabel.trim()
    if (win.isNotEmpty()) {
        append(" $win")
    }
    if (!quota.resetsIn.isNullOrBlank() && quota.usedPct >= 75) {
        append(" · ${quota.resetsIn}")
    }
}

/**
 * Compact, non-intrusive inline quota indicator pill sitting cleanly in the composer bar strip.
 */
@Composable
fun ComposerQuotaPill(
    quota: ActiveQuotaStatus?,
    onClickQuota: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current

    if (quota == null) return

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp),
    ) {
        val toneColor = when {
            quota.isAtLimit -> colors.bad
            quota.isNearLimit -> colors.bad
            quota.usedPct >= 75 -> colors.warn
            else -> colors.accent
        }
        val pillBg = when {
            quota.isNearLimit -> colors.badSoft
            quota.usedPct >= 75 -> colors.warnSoft
            else -> colors.surface.copy(alpha = 0.85f)
        }
        val pillBorder = when {
            quota.isNearLimit -> colors.bad.copy(alpha = 0.45f)
            quota.usedPct >= 75 -> colors.warn.copy(alpha = 0.4f)
            else -> colors.hairline
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(pillBg)
                .border(0.5.dp, pillBorder, RoundedCornerShape(999.dp))
                .pcHoverHighlight()
                .clickable(onClick = onClickQuota)
                .padding(horizontal = 9.dp, vertical = 4.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(toneColor),
            )
            // Mini meter track (4px height per docs/DESIGN.md)
            Box(
                modifier = Modifier
                    .width(24.dp)
                    .height(4.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(colors.meterTrack),
            ) {
                val fillFrac = (quota.remainingPct / 100f).coerceIn(0f, 1f)
                Box(
                    modifier = Modifier
                        .fillMaxWidth(fillFrac)
                        .height(4.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(toneColor),
                )
            }
            Text(
                text = formatQuotaPillLabel(quota),
                color = if (quota.isNearLimit) colors.bad else colors.textDim,
                style = type.micro.tabular(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Clean 1-tap "Near/at limit — Switch instance" banner shown above the composer when the active
 * Antigravity/Claude instance reaches >= 90% utilization.
 */
@Composable
fun QuotaSwitchBanner(
    quota: ActiveQuotaStatus,
    onSwitchSuggested: (SuggestedInstanceSwitch) -> Unit,
    onOpenPicker: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val isCritical = quota.isAtLimit
    val tone = if (isCritical) colors.bad else colors.warn
    val bg = if (isCritical) colors.badSoft else colors.warnSoft
    val heading = if (isCritical) {
        "At limit (${quota.usedPct}%)"
    } else {
        "Near limit (${quota.usedPct}%)"
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(bg)
            .border(0.5.dp, tone.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
            .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
    ) {
        Icon(
            imageVector = Icons.Rounded.WarningAmber,
            contentDescription = null,
            tint = tone,
            modifier = Modifier.size(16.dp),
        )
        Column(
            verticalArrangement = Arrangement.spacedBy(1.dp),
            modifier = Modifier.weight(1f),
        ) {
            Text(
                text = heading,
                color = tone,
                style = type.caption.tabular().copy(fontWeight = FontWeight.SemiBold),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val sub = buildString {
                append(quota.activeLabel)
                if (!quota.resetsIn.isNullOrBlank()) {
                    append(" · resets ${quota.resetsIn}")
                }
            }
            Text(
                text = sub,
                color = colors.textDim,
                style = type.micro.tabular(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        val suggested = quota.suggestedSwitch
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier
                .height(32.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(colors.surface)
                .border(0.5.dp, colors.hairline, RoundedCornerShape(10.dp))
                .pcHoverHighlight()
                .clickable {
                    if (suggested != null) {
                        onSwitchSuggested(suggested)
                    } else {
                        onOpenPicker()
                    }
                }
                .padding(horizontal = 10.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.SwapHoriz,
                contentDescription = null,
                tint = colors.accent,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = if (suggested != null) "Switch · ${suggested.targetLabel}" else "Switch instance",
                color = colors.text,
                style = type.micro.copy(fontWeight = FontWeight.SemiBold),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .pcHoverHighlight()
                .clickable(onClick = onDismiss),
        ) {
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = "Dismiss limit notice",
                tint = colors.textDim,
                modifier = Modifier.size(14.dp),
            )
        }
    }
}
