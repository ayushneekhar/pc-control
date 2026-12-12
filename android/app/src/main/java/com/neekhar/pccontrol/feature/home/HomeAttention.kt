package com.neekhar.pccontrol.feature.home

import com.neekhar.pccontrol.feature.system.HealthProblem
import com.neekhar.pccontrol.feature.system.VpnState
import java.net.URI

enum class HomeAttentionTone {
    WARN,
    BAD,
}

enum class HomeAttentionAction {
    UNLOCK_KEYRING,
    OPEN_SERVICES,
    OPEN_SETTINGS,
    OPEN_DOWNLOADS,
    OPEN_SPACE,
}

data class HomeAttentionItem(
    val label: String,
    val tone: HomeAttentionTone,
    val action: HomeAttentionAction,
    val unit: String? = null,
    val detail: String? = null,
)

data class HomeAttentionSummary(
    val items: List<HomeAttentionItem>,
) {
    val primary: HomeAttentionItem get() = items.first()
    val primaryAction: HomeAttentionAction get() = primary.action
    val tone: HomeAttentionTone get() = primary.tone
    val summaryText: String get() = primary.label
}

fun formatHomeTitle(host: String?, fallbackUrl: String? = null): String {
    val raw = host?.trim().orEmpty()
    if (raw.isNotEmpty()) {
        val short = PcFormatters.formatShortHost(raw)
        if (short.isNotBlank()) return short
    }
    val urlRaw = fallbackUrl?.trim().orEmpty()
    if (urlRaw.isNotEmpty()) {
        val parsedHost = runCatching { URI(urlRaw).host }.getOrNull()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: urlRaw
                .removePrefix("https://")
                .removePrefix("http://")
                .substringBefore('/')
                .substringBefore(':')
                .trim()
        val shortFromUrl = PcFormatters.formatShortHost(parsedHost)
        if (shortFromUrl.isNotBlank()) return shortFromUrl
    }
    return "PC Control"
}

fun formatHomeUptimeSubtitle(uptimeSeconds: Double?): String? {
    if (uptimeSeconds == null || !uptimeSeconds.isFinite() || uptimeSeconds <= 0.0) return null
    return "up ${PcFormatters.formatUptimeShort(uptimeSeconds)}"
}

/**
 * Surfaces only genuine exceptions on Home (locked keyring, disconnected VPN, or health problems).
 * Returns null when everything is healthy so no always-on status row clutters the screen.
 */
fun buildHomeAttentionSummary(
    keyring: KeyringStatus?,
    vpn: VpnState?,
    problems: List<HealthProblem>,
): HomeAttentionSummary? {
    val items = mutableListOf<HomeAttentionItem>()

    if (keyring?.locked == true) {
        items.add(
            HomeAttentionItem(
                label = "Keyring locked",
                tone = HomeAttentionTone.WARN,
                action = HomeAttentionAction.UNLOCK_KEYRING,
            ),
        )
    }

    val vpnDown = vpn != null && vpn.enabled && !vpn.tunnelUp
    if (vpnDown) {
        items.add(
            HomeAttentionItem(
                label = "VPN disconnected",
                tone = HomeAttentionTone.WARN,
                action = HomeAttentionAction.OPEN_SETTINGS,
            ),
        )
    }

    val remainingProblems = if (vpnDown) {
        problems.filterNot { it.kind == "vpn" }
    } else {
        problems
    }

    remainingProblems.forEach { problem ->
        val unit = problem.unit?.takeIf { it.isNotBlank() }
        val title = problem.title.ifBlank { "Service issue" }
        items.add(
            HomeAttentionItem(
                label = if (unit == null || title.contains(unit.removeSuffix(".service"), ignoreCase = true)) {
                    title
                } else {
                    "${unit.removeSuffix(".service")} · $title"
                },
                tone = if (problem.severity == "bad") HomeAttentionTone.BAD else HomeAttentionTone.WARN,
                action = when (problem.kind) {
                    "downloads", "stalled", "arr" -> HomeAttentionAction.OPEN_DOWNLOADS
                    "disk" -> HomeAttentionAction.OPEN_SPACE
                    "vpn" -> HomeAttentionAction.OPEN_SETTINGS
                    else -> HomeAttentionAction.OPEN_SERVICES
                },
                unit = unit,
                detail = problem.detail?.takeIf { it.isNotBlank() },
            ),
        )
    }

    if (items.isEmpty()) return null

    return HomeAttentionSummary(items.sortedByDescending { it.tone == HomeAttentionTone.BAD })
}
