package com.neekhar.pccontrol.core.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.window.core.layout.WindowHeightSizeClass
import androidx.window.core.layout.WindowWidthSizeClass
import com.neekhar.pccontrol.core.theme.PcDimens
import com.neekhar.pccontrol.core.theme.PcTheme

enum class PcWidthClass {
    Compact,
    Medium,
    Expanded,
}

/**
 * Pure JVM layout calculation helpers for Samsung DeX, tablets, and resizable windows.
 * Keeps compact phones (< 600dp) completely unchanged while scaling grids, rail navigation,
 * two-pane splits, and reading widths cleanly as window size grows.
 */
object AdaptiveLayoutMetrics {
    const val MEDIUM_MIN_WIDTH_DP = 600
    const val EXPANDED_MIN_WIDTH_DP = 840
    const val NAV_RAIL_WIDTH_DP = 80

    fun classifyWidth(widthDp: Int): PcWidthClass = when {
        widthDp >= EXPANDED_MIN_WIDTH_DP -> PcWidthClass.Expanded
        widthDp >= MEDIUM_MIN_WIDTH_DP -> PcWidthClass.Medium
        else -> PcWidthClass.Compact
    }

    fun useNavigationRail(widthClass: PcWidthClass): Boolean =
        widthClass != PcWidthClass.Compact

    fun useTwoPane(widthClass: PcWidthClass, availableWidthDp: Int = EXPANDED_MIN_WIDTH_DP): Boolean =
        widthClass == PcWidthClass.Expanded && availableWidthDp >= EXPANDED_MIN_WIDTH_DP

    /**
     * Number of poster grid columns for Watch/Seerr grids.
     * Compact phones (< 520dp) always keep 3 columns.
     */
    fun posterGridColumns(availableWidthDp: Int): Int = when {
        availableWidthDp >= 1160 -> 7
        availableWidthDp >= 920 -> 6
        availableWidthDp >= 700 -> 5
        availableWidthDp >= 520 -> 4
        else -> 3
    }

    /**
     * Maximum centered content width for single-column screens so cards and text
     * never stretch edge-to-edge on ultrawide DeX monitors. Returns `null` on Compact
     * phones so existing phone layouts stay untouched.
     */
    fun contentMaxWidthDp(widthClass: PcWidthClass, wideContent: Boolean = false): Int? = when (widthClass) {
        PcWidthClass.Compact -> null
        PcWidthClass.Medium -> if (wideContent) 840 else 760
        PcWidthClass.Expanded -> if (wideContent) 1080 else 920
    }

    /**
     * List pane width in dp for standard two-pane list-detail screens (Services, Chat history).
     */
    fun listPaneWidthDp(
        totalWidthDp: Int,
        minDp: Int = 300,
        maxDp: Int = 400,
        fraction: Float = 0.36f,
    ): Int {
        val raw = (totalWidthDp * fraction).toInt()
        return raw.coerceIn(minDp, maxDp.coerceAtLeast(minDp))
    }

    /**
     * Horizontal side padding in dp needed to center content up to [maxContentWidthDp]
     * inside [availableWidthDp] while preserving full-width LazyColumn scroll hit-testing
     * (so mouse wheel scrolling works even when the pointer is in the side margins).
     */
    fun centeredHorizontalPaddingDp(
        availableWidthDp: Int,
        maxContentWidthDp: Int?,
        minPaddingDp: Int = 18,
    ): Int {
        if (maxContentWidthDp == null) return minPaddingDp
        val extra = (availableWidthDp - maxContentWidthDp) / 2
        return maxOf(minPaddingDp, extra)
    }

    /**
     * Whether context actions should display as a pointer-anchored dropdown menu
     * instead of a modal bottom sheet.
     */
    fun useContextDropdownMenu(widthClass: PcWidthClass, triggeredByMouse: Boolean): Boolean =
        triggeredByMouse || widthClass != PcWidthClass.Compact
}

@Immutable
data class PcWindowInfo(
    val widthClass: PcWidthClass,
    val heightCompact: Boolean,
    val widthDp: Int,
    val heightDp: Int,
) {
    val isCompact: Boolean get() = widthClass == PcWidthClass.Compact
    val isMedium: Boolean get() = widthClass == PcWidthClass.Medium
    val isExpanded: Boolean get() = widthClass == PcWidthClass.Expanded
    val useNavigationRail: Boolean get() = AdaptiveLayoutMetrics.useNavigationRail(widthClass)
    val useTwoPane: Boolean get() = AdaptiveLayoutMetrics.useTwoPane(widthClass, widthDp)
    val contentWidthDp: Int
        get() = if (useNavigationRail) (widthDp - AdaptiveLayoutMetrics.NAV_RAIL_WIDTH_DP).coerceAtLeast(320) else widthDp
}

val LocalPcWindowInfo = staticCompositionLocalOf {
    PcWindowInfo(
        widthClass = PcWidthClass.Compact,
        heightCompact = false,
        widthDp = 390,
        heightDp = 844,
    )
}

@Composable
fun rememberPcWindowInfo(): PcWindowInfo {
    val adaptiveInfo = currentWindowAdaptiveInfo()
    val config = LocalConfiguration.current
    val widthClass = when (adaptiveInfo.windowSizeClass.windowWidthSizeClass) {
        WindowWidthSizeClass.EXPANDED -> PcWidthClass.Expanded
        WindowWidthSizeClass.MEDIUM -> PcWidthClass.Medium
        else -> PcWidthClass.Compact
    }
    val heightCompact = adaptiveInfo.windowSizeClass.windowHeightSizeClass == WindowHeightSizeClass.COMPACT
    return PcWindowInfo(
        widthClass = widthClass,
        heightCompact = heightCompact,
        widthDp = config.screenWidthDp.coerceAtLeast(320),
        heightDp = config.screenHeightDp.coerceAtLeast(320),
    )
}

/**
 * Centers content and caps its width on Medium / Expanded windows so single-column feeds
 * never stretch awkwardly across wide DeX monitors. On Compact phones, fills max width unchanged.
 */
@Composable
fun PcAdaptiveContentBox(
    modifier: Modifier = Modifier,
    maxWidth: Dp = 920.dp,
    wideContent: Boolean = false,
    contentAlignment: Alignment = Alignment.TopCenter,
    content: @Composable BoxScope.() -> Unit,
) {
    val windowInfo = LocalPcWindowInfo.current
    val capDp = AdaptiveLayoutMetrics.contentMaxWidthDp(windowInfo.widthClass, wideContent = wideContent)
    val resolvedMax = capDp?.dp?.let { minOf(it, maxWidth) }
    Box(
        modifier = modifier.fillMaxWidth(),
        contentAlignment = contentAlignment,
    ) {
        Box(
            modifier = if (resolvedMax != null) {
                Modifier
                    .fillMaxWidth()
                    .widthIn(max = resolvedMax)
            } else {
                Modifier.fillMaxWidth()
            },
            content = content,
        )
    }
}

/**
 * Modifier that constrains an item to a centered readable width on Medium/Expanded windows
 * while leaving Compact phones untouched.
 */
@Composable
fun Modifier.pcReadableWidth(
    maxWidth: Dp = 920.dp,
    wideContent: Boolean = false,
): Modifier {
    val windowInfo = LocalPcWindowInfo.current
    val capDp = AdaptiveLayoutMetrics.contentMaxWidthDp(windowInfo.widthClass, wideContent = wideContent)
    val resolvedMax = capDp?.dp?.let { minOf(it, maxWidth) } ?: return this.fillMaxWidth()
    return this.widthIn(max = resolvedMax).fillMaxWidth()
}

/**
 * Computes horizontal padding for a full-width LazyColumn/Scroll container so cards cap
 * at [maxWidth] on Medium/Expanded windows while keeping mouse-wheel hit-testing across
 * the entire window width. Always returns [minPadding] on Compact phones.
 */
@Composable
fun rememberAdaptiveHorizontalPadding(
    maxWidth: Dp = 920.dp,
    minPadding: Dp = PcDimens.ScreenPad,
    wideContent: Boolean = false,
): Dp {
    val windowInfo = LocalPcWindowInfo.current
    val capDp = AdaptiveLayoutMetrics.contentMaxWidthDp(windowInfo.widthClass, wideContent = wideContent)
        ?: return minPadding
    val resolvedCap = minOf(capDp, maxWidth.value.toInt())
    return AdaptiveLayoutMetrics.centeredHorizontalPaddingDp(
        availableWidthDp = windowInfo.contentWidthDp,
        maxContentWidthDp = resolvedCap,
        minPaddingDp = minPadding.value.toInt(),
    ).dp
}

/**
 * Clean two-pane list-detail layout for Expanded windows with a subtle hairline vertical divider.
 */
@Composable
fun PcTwoPaneLayout(
    listPaneWidth: Dp,
    listPane: @Composable () -> Unit,
    detailPane: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PcTheme.colors
    Row(
        modifier = modifier
            .fillMaxSize()
            .background(colors.bg),
    ) {
        Box(
            modifier = Modifier
                .width(listPaneWidth)
                .fillMaxHeight(),
        ) {
            listPane()
        }
        VerticalDivider(
            modifier = Modifier.fillMaxHeight(),
            thickness = 0.5.dp,
            color = colors.hairline,
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
        ) {
            detailPane()
        }
    }
}
