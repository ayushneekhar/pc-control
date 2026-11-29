package com.neekhar.pccontrol.core.ui

import android.view.PointerIcon as AndroidPointerIcon
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.neekhar.pccontrol.core.theme.PcDimens
import com.neekhar.pccontrol.core.theme.PcTheme
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Pure JVM helpers for mouse/trackpad scroll math and context menu anchoring.
 */
object PointerMath {
    const val DEFAULT_WHEEL_STEP_PX = 96f

    /**
     * Resolves horizontal scroll delta in pixels from a pointer scroll event.
     * - Horizontal trackpad/tilt scroll (`scrollDeltaX != 0`) scrolls horizontally.
     * - Shift + vertical wheel (`shiftPressed && scrollDeltaY != 0`) also scrolls horizontally.
     * - Plain vertical wheel returns 0 so vertical page scrolling is never trapped.
     */
    fun resolveHorizontalWheelDeltaPx(
        scrollDeltaX: Float,
        scrollDeltaY: Float,
        shiftPressed: Boolean,
        stepPx: Float = DEFAULT_WHEEL_STEP_PX,
    ): Float {
        if (scrollDeltaX != 0f) return scrollDeltaX * stepPx
        if (shiftPressed && scrollDeltaY != 0f) return scrollDeltaY * stepPx
        return 0f
    }

    /**
     * Converts a local pointer position (in px) inside an anchor container to a safe [DpOffset]
     * for [DropdownMenu], clamping negative coordinates to zero.
     */
    fun clampAnchorOffsetDp(
        pointerPxX: Float,
        pointerPxY: Float,
        density: Float,
    ): Pair<Float, Float> {
        val safeDensity = if (density > 0f) density else 1f
        val xDp = (pointerPxX / safeDensity).coerceAtLeast(0f)
        val yDp = (pointerPxY / safeDensity).coerceAtLeast(0f)
        return xDp to yDp
    }
}

/**
 * Hidden mouse cursor icon (used by desktop video player when controls auto-hide).
 */
val HiddenPointerIcon: PointerIcon = PointerIcon(AndroidPointerIcon.TYPE_NULL)

/**
 * Computes a subtle, DESIGN.md-compliant hover fill color (no glow, no blue/purple).
 */
fun pcHoverColor(base: Color, hovered: Boolean, isDark: Boolean): Color {
    if (!hovered) return base
    val tint = if (isDark) Color.White.copy(alpha = 0.055f) else Color.Black.copy(alpha = 0.045f)
    return if (base == Color.Transparent) tint else tint.compositeOver(base)
}

@Composable
fun animatePcHoverColor(
    base: Color,
    hovered: Boolean,
    isDark: Boolean = PcTheme.colors.isDark,
    label: String = "pcHoverColor",
): Color {
    val target = pcHoverColor(base = base, hovered = hovered, isDark = isDark)
    val animated by animateColorAsState(
        targetValue = target,
        animationSpec = tween(durationMillis = 120),
        label = label,
    )
    return animated
}

/**
 * Adds hand pointer cursor on mouse hover when [enabled].
 */
fun Modifier.pcPointerHand(enabled: Boolean = true): Modifier =
    if (enabled) pointerHoverIcon(PointerIcon.Hand) else this

/**
 * Adds I-beam text cursor on mouse hover when [enabled].
 */
fun Modifier.pcTextCursor(enabled: Boolean = true): Modifier =
    if (enabled) pointerHoverIcon(PointerIcon.Text) else this

/**
 * Adds a subtle animated hover overlay tint + hand pointer cursor for clickable surfaces
 * that don't already manage their own [MutableInteractionSource] hover background.
 */
fun Modifier.pcHoverHighlight(
    enabled: Boolean = true,
    interactionSource: MutableInteractionSource? = null,
    handCursor: Boolean = true,
): Modifier = composed {
    if (!enabled) return@composed this
    val colors = PcTheme.colors
    val source = interactionSource ?: remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val overlay by animateColorAsState(
        targetValue = if (hovered) {
            if (colors.isDark) Color.White.copy(alpha = 0.055f) else Color.Black.copy(alpha = 0.045f)
        } else {
            Color.Transparent
        },
        animationSpec = tween(durationMillis = 120),
        label = "pcHoverOverlay",
    )
    this
        .hoverable(interactionSource = source, enabled = true)
        .then(if (handCursor) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)
        .background(overlay)
}

/**
 * Listens for mouse secondary button (right-click) press events and invokes [onSecondaryClick]
 * with the pointer's local [Offset] inside this composable.
 */
fun Modifier.onSecondaryClick(
    enabled: Boolean = true,
    onSecondaryClick: (Offset) -> Unit,
): Modifier {
    if (!enabled) return this
    return pointerInput(enabled, onSecondaryClick) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Main)
                if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                    val change = event.changes.firstOrNull()
                    if (change != null && !change.isConsumed) {
                        change.consume()
                        onSecondaryClick(change.position)
                    }
                }
            }
        }
    }
}

/**
 * Smooth horizontal wheel / trackpad scroll support for horizontal [LazyListState] carousels.
 * Handles trackpad horizontal swipes (`scrollDelta.x`) and Shift+wheel without blocking
 * vertical page scroll on normal mouse wheels.
 */
fun Modifier.pcHorizontalWheelScroll(listState: LazyListState): Modifier = composed {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val stepPx = remember(density) { with(density) { 64.dp.toPx() } }
    pointerInput(listState, stepPx) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Main)
                if (event.type == PointerEventType.Scroll) {
                    val change = event.changes.firstOrNull() ?: continue
                    val deltaPx = PointerMath.resolveHorizontalWheelDeltaPx(
                        scrollDeltaX = change.scrollDelta.x,
                        scrollDeltaY = change.scrollDelta.y,
                        shiftPressed = event.keyboardModifiers.isShiftPressed,
                        stepPx = stepPx,
                    )
                    if (deltaPx != 0f) {
                        change.consume()
                        scope.launch {
                            listState.scrollBy(deltaPx)
                        }
                    }
                }
            }
        }
    }
}

/**
 * Smooth horizontal wheel / trackpad scroll support for [ScrollState] horizontal strips.
 */
fun Modifier.pcHorizontalWheelScroll(scrollState: ScrollState): Modifier = composed {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val stepPx = remember(density) { with(density) { 64.dp.toPx() } }
    pointerInput(scrollState, stepPx) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Main)
                if (event.type == PointerEventType.Scroll) {
                    val change = event.changes.firstOrNull() ?: continue
                    val deltaPx = PointerMath.resolveHorizontalWheelDeltaPx(
                        scrollDeltaX = change.scrollDelta.x,
                        scrollDeltaY = change.scrollDelta.y,
                        shiftPressed = event.keyboardModifiers.isShiftPressed,
                        stepPx = stepPx,
                    )
                    if (deltaPx != 0f) {
                        change.consume()
                        scope.launch {
                            scrollState.scrollBy(deltaPx)
                        }
                    }
                }
            }
        }
    }
}

/**
 * Wraps a horizontal [LazyRow] carousel so mouse users on DeX/large screens get subtle
 * hover-revealed left/right scroll buttons in addition to trackpad/wheel scrolling.
 * On Compact phones this renders [content] directly with zero visual change.
 */
@Composable
fun PcDesktopHorizontalCarousel(
    listState: LazyListState,
    modifier: Modifier = Modifier,
    scrollStepDp: Float = 360f,
    content: @Composable () -> Unit,
) {
    val windowInfo = LocalPcWindowInfo.current
    if (windowInfo.isCompact) {
        Box(modifier = modifier.fillMaxWidth()) {
            content()
        }
        return
    }

    val colors = PcTheme.colors
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val hoverSource = remember { MutableInteractionSource() }
    val isHovered by hoverSource.collectIsHoveredAsState()
    val canScrollBack by remember(listState) { derivedStateOf { listState.canScrollBackward } }
    val canScrollForward by remember(listState) { derivedStateOf { listState.canScrollForward } }
    val stepPx = remember(density, scrollStepDp) { with(density) { scrollStepDp.dp.toPx() } }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .hoverable(hoverSource)
            .pcHorizontalWheelScroll(listState),
    ) {
        content()

        AnimatedVisibility(
            visible = isHovered && canScrollBack,
            enter = fadeIn(tween(140)),
            exit = fadeOut(tween(140)),
            modifier = Modifier
                .align(Alignment.CenterStart)
                .padding(start = 8.dp),
        ) {
            CarouselChevronButton(
                icon = Icons.AutoMirrored.Rounded.KeyboardArrowLeft,
                contentDescription = "Scroll left",
                onClick = {
                    scope.launch {
                        val current = listState.firstVisibleItemIndex
                        val target = (current - 2).coerceAtLeast(0)
                        if (target != current) {
                            listState.animateScrollToItem(target)
                        } else {
                            listState.scrollBy(-stepPx)
                        }
                    }
                },
            )
        }

        AnimatedVisibility(
            visible = isHovered && canScrollForward,
            enter = fadeIn(tween(140)),
            exit = fadeOut(tween(140)),
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(end = 8.dp),
        ) {
            CarouselChevronButton(
                icon = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = "Scroll right",
                onClick = {
                    scope.launch {
                        val lastIdx = (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
                        val target = (listState.firstVisibleItemIndex + 2).coerceAtMost(lastIdx)
                        if (target != listState.firstVisibleItemIndex) {
                            listState.animateScrollToItem(target)
                        } else {
                            listState.scrollBy(stepPx)
                        }
                    }
                },
            )
        }
    }
}

@Composable
private fun CarouselChevronButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
) {
    val colors = PcTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val bg = animatePcHoverColor(
        base = colors.surface.copy(alpha = 0.92f),
        hovered = hovered,
        isDark = colors.isDark,
        label = "carouselChevronBg",
    )
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(36.dp)
            .clip(CircleShape)
            .background(bg)
            .border(0.5.dp, colors.hairline, CircleShape)
            .hoverable(interactionSource)
            .pcPointerHand()
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            ),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = colors.text,
            modifier = Modifier.size(20.dp),
        )
    }
}

/**
 * Pointer-anchored context menu styled with PC Control DESIGN.md tokens
 * (`surfaceRaised` + `0.5.dp` `hairline` border, `12.dp` corners, no blue/purple).
 */
@Composable
fun PcContextDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    anchorOffset: Offset = Offset.Zero,
    modifier: Modifier = Modifier,
    headerTitle: String? = null,
    headerSubtitle: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    val anchorX = anchorOffset.x.coerceAtLeast(0f).roundToInt()
    val anchorY = anchorOffset.y.coerceAtLeast(0f).roundToInt()

    Box(
        modifier = Modifier
            .offset { IntOffset(anchorX, anchorY) }
            .size(0.dp),
    ) {
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = onDismissRequest,
            offset = DpOffset(0.dp, 2.dp),
            shape = RoundedCornerShape(PcDimens.RadiusMd),
            containerColor = colors.surfaceRaised,
            tonalElevation = 0.dp,
            shadowElevation = 6.dp,
            border = androidx.compose.foundation.BorderStroke(0.5.dp, colors.hairline),
            modifier = modifier.widthIn(min = 210.dp, max = 300.dp),
        ) {
            if (!headerTitle.isNullOrBlank()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = headerTitle,
                        color = colors.text,
                        style = type.caption.copy(fontWeight = FontWeight.SemiBold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!headerSubtitle.isNullOrBlank()) {
                        Text(
                            text = headerSubtitle,
                            color = colors.textFaint,
                            style = type.micro,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .background(colors.hairline)
                        .defaultMinSize(minHeight = 0.5.dp),
                )
            }
            content()
        }
    }
}

@Composable
fun PcContextMenuItem(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    subtitle: String? = null,
    iconTint: Color? = null,
    danger: Boolean = false,
    enabled: Boolean = true,
) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val bg = animatePcHoverColor(
        base = Color.Transparent,
        hovered = hovered && enabled,
        isDark = colors.isDark,
        label = "pcContextMenuItemBg",
    )
    val resolvedFg = when {
        !enabled -> colors.textFaint
        danger -> colors.bad
        else -> colors.text
    }
    val resolvedIconTint = when {
        !enabled -> colors.textFaint
        iconTint != null -> iconTint
        danger -> colors.bad
        else -> colors.textDim
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp, vertical = 1.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .alpha(if (enabled) 1f else 0.45f)
            .hoverable(interactionSource = interactionSource, enabled = enabled)
            .pcPointerHand(enabled = enabled)
            .clickable(
                enabled = enabled,
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = resolvedIconTint,
                modifier = Modifier.size(18.dp),
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            Text(
                text = label,
                color = resolvedFg,
                style = type.body.copy(fontWeight = FontWeight.Medium),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    color = colors.textFaint,
                    style = type.micro,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
