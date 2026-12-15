package com.neekhar.pccontrol.core.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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

    /**
     * True for DeX / desktop / tablet landscape layouts where multi-column dashboards and
     * master-detail panes have comfortable room in both width and height (avoids triggering
     * desktop multi-column layouts on phones rotated into landscape).
     */
    fun isDesktopLayout(widthClass: PcWidthClass, heightCompact: Boolean): Boolean =
        widthClass == PcWidthClass.Expanded && !heightCompact

    /**
     * Hero banner height in dp for Watch/Seerr. Compact phones retain the exact 430dp hero;
     * Medium/Expanded desktop windows scale cleanly with viewport height so both the hero
     * and the first content shelf fit comfortably above the fold.
     */
    fun watchHeroHeightDp(
        availableWidthDp: Int,
        windowHeightDp: Int,
        isCompact: Boolean,
    ): Int {
        if (isCompact) return 430
        val heightBased = (windowHeightDp * 0.48f).toInt().coerceIn(310, 420)
        return if (availableWidthDp < 720) minOf(heightBased, 340) else heightBased
    }

    /**
     * Poster card width in dp for horizontal Watch/Seerr shelves.
     * Compact phones keep 108dp unchanged; DeX/desktop windows scale up to crisp desktop posters.
     */
    fun watchPosterCardWidthDp(availableWidthDp: Int, isCompact: Boolean): Int {
        if (isCompact) return 108
        return when {
            availableWidthDp >= 1160 -> 152
            availableWidthDp >= 840 -> 140
            else -> 124
        }
    }

    /**
     * Continue Watching landscape card width in dp for horizontal shelves.
     * Compact phones keep 214dp unchanged; DeX/desktop windows widen for sharper artwork.
     */
    fun watchContinueCardWidthDp(availableWidthDp: Int, isCompact: Boolean): Int {
        if (isCompact) return 214
        return when {
            availableWidthDp >= 1160 -> 288
            availableWidthDp >= 840 -> 264
            else -> 240
        }
    }

    /**
     * Column count for desktop dashboards (Home, Vitals, Settings, Downloads, etc.).
     */
    fun dashboardColumns(
        widthClass: PcWidthClass,
        heightCompact: Boolean,
        availableWidthDp: Int,
    ): Int = if (isDesktopLayout(widthClass, heightCompact) && availableWidthDp >= 820) 2 else 1

    /**
     * Grid column count for Cat Cams detection snapshots.
     * Compact phones keep 2 columns unchanged; Medium/Expanded windows scale up to 5 columns.
     */
    fun detectionsGridColumns(availableWidthDp: Int, isCompact: Boolean): Int {
        if (isCompact) return 2
        return when {
            availableWidthDp >= 1280 -> 5
            availableWidthDp >= 980 -> 4
            availableWidthDp >= 640 -> 3
            else -> 2
        }
    }

    /**
     * Safe max dialog width for desktop dialogs that replace mobile bottom sheets on Medium/Expanded windows.
     */
    fun desktopDialogMaxWidthDp(availableWidthDp: Int, preferredMaxDp: Int = 540): Int =
        (availableWidthDp - 48).coerceAtLeast(320).coerceAtMost(preferredMaxDp)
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
    val isDesktopLayout: Boolean get() = AdaptiveLayoutMetrics.isDesktopLayout(widthClass, heightCompact)
    val useNavigationRail: Boolean get() = AdaptiveLayoutMetrics.useNavigationRail(widthClass)
    val useTwoPane: Boolean get() = AdaptiveLayoutMetrics.useTwoPane(widthClass, widthDp)
    val contentWidthDp: Int
        get() = if (useNavigationRail) (widthDp - AdaptiveLayoutMetrics.NAV_RAIL_WIDTH_DP).coerceAtLeast(320) else widthDp
    val isWideDesktop: Boolean get() = isDesktopLayout && contentWidthDp >= 1040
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

/**
 * Caps a segmented control's width on Medium/Expanded desktop windows so 2-4 option switches
 * look like native desktop tab bars rather than stretching 1400dp wide. Leaves Compact phones untouched.
 */
@Composable
fun Modifier.pcDesktopSegmentedWidth(maxWidth: Dp = 380.dp): Modifier {
    val windowInfo = LocalPcWindowInfo.current
    return if (windowInfo.isCompact) this else this.widthIn(max = maxWidth)
}

/**
 * Responsive 2-column desktop row that stacks vertically when not in desktop layout.
 * Keeps Compact and Medium layouts completely single-column while turning dashboards,
 * forms, and telemetry views into crisp side-by-side desktop panes on Expanded DeX windows.
 */
@Composable
fun PcDesktopTwoColumnRow(
    left: @Composable ColumnScope.() -> Unit,
    right: @Composable ColumnScope.() -> Unit,
    modifier: Modifier = Modifier,
    useTwoColumns: Boolean = LocalPcWindowInfo.current.isDesktopLayout,
    leftWeight: Float = 1f,
    rightWeight: Float = 1f,
    horizontalGap: Dp = PcDimens.Space4,
    verticalGap: Dp = PcDimens.Space4,
) {
    if (useTwoColumns) {
        Row(
            modifier = modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(horizontalGap),
            verticalAlignment = Alignment.Top,
        ) {
            Column(
                modifier = Modifier.weight(leftWeight),
                verticalArrangement = Arrangement.spacedBy(verticalGap),
                content = left,
            )
            Column(
                modifier = Modifier.weight(rightWeight),
                verticalArrangement = Arrangement.spacedBy(verticalGap),
                content = right,
            )
        }
    } else {
        Column(
            modifier = modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(verticalGap),
        ) {
            left()
            right()
        }
    }
}
