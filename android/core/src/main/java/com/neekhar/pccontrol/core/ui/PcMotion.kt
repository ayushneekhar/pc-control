package com.neekhar.pccontrol.core.ui

import android.content.Context
import android.provider.Settings
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.Crossfade
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.neekhar.pccontrol.core.theme.PcTheme
import com.neekhar.pccontrol.core.theme.TabularNumStyle
import com.neekhar.pccontrol.core.theme.tabular
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure-Kotlin motion helpers (unit-tested on JVM without Android framework dependencies).
 */
object PcMotionMath {
    private val FIRST_NUMBER_REGEX = Regex("""-?\d+(?:\.\d+)?""")

    /**
     * Returns `true` when Android's global animator duration scale disables animations (`<= 0f` or non-finite).
     */
    fun isReducedMotionScale(animatorDurationScale: Float): Boolean =
        !animatorDurationScale.isFinite() || animatorDurationScale <= 0f

    /**
     * Clamps press-scale targets into a restrained native range so taps feel crisp, never squishy.
     */
    fun clampPressScale(scale: Float): Float =
        if (scale.isFinite()) scale.coerceIn(0.92f, 1.0f) else 0.97f

    /**
     * Compares the first numeric token in [previous] and [current] to pick a vertical roll direction:
     * - `1` when value increased (roll upward)
     * - `-1` when value decreased (roll downward)
     * - `0` when equal or non-numeric
     */
    fun compareNumericTrend(previous: String?, current: String): Int {
        if (previous == null || previous == current) return 0
        val prevVal = FIRST_NUMBER_REGEX.find(previous)?.value?.toDoubleOrNull() ?: return 0
        val currVal = FIRST_NUMBER_REGEX.find(current)?.value?.toDoubleOrNull() ?: return 0
        return when {
            currVal > prevVal -> 1
            currVal < prevVal -> -1
            else -> 0
        }
    }

    /**
     * Returns `true` if [text] contains at least one ASCII digit (useful for deciding whether a
     * status string should slot-roll like a metric/uptime or simply crossfade).
     */
    fun hasNumericContent(text: String): Boolean = text.any { it in '0'..'9' }
}

/**
 * Restrained native motion tokens for PC Control:
 * crisp critically-damped springs (no flashy bounce), fast soft fades, and smooth telemetry easing.
 */
object PcMotion {
    const val FadeFast = 160
    const val FadeStandard = 220
    const val CrossfadeSkeleton = 180
    const val RollDuration = 220
    const val MeterDuration = 320
    const val BreathDuration = 1400
    const val BorderBreathDuration = 1750

    /** Crisp native deceleration curve. */
    val EaseOut = CubicBezierEasing(0.16f, 1f, 0.3f, 1f)
    val EaseStandard = FastOutSlowInEasing
    val EaseIn = FastOutLinearInEasing

    /** Crisp damped spring for press feedback and micro selection nudges. */
    val SpringSnappy: SpringSpec<Float> = spring(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessHigh,
    )

    /** Smooth damped spring for pill glides, card placement, and size morphs. */
    val SpringGentle: SpringSpec<Float> = spring(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMediumLow,
    )

    fun <T> springSnappy(visibilityThreshold: T? = null): SpringSpec<T> = spring(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessHigh,
        visibilityThreshold = visibilityThreshold,
    )

    fun <T> springGentle(visibilityThreshold: T? = null): SpringSpec<T> = spring(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMediumLow,
        visibilityThreshold = visibilityThreshold,
    )

    fun <T> fadeSpec(
        durationMillis: Int = FadeStandard,
        reducedMotion: Boolean = false,
    ): FiniteAnimationSpec<T> = if (reducedMotion) {
        snap()
    } else {
        tween(durationMillis = durationMillis, easing = EaseOut)
    }

    fun floatSpec(
        durationMillis: Int = MeterDuration,
        reducedMotion: Boolean = false,
    ): FiniteAnimationSpec<Float> = if (reducedMotion) {
        snap()
    } else {
        tween(durationMillis = durationMillis, easing = EaseOut)
    }

    fun <T> snappySpec(
        reducedMotion: Boolean = false,
        visibilityThreshold: T? = null,
    ): FiniteAnimationSpec<T> = if (reducedMotion) {
        snap()
    } else {
        springSnappy(visibilityThreshold)
    }

    fun <T> gentleSpec(
        reducedMotion: Boolean = false,
        visibilityThreshold: T? = null,
    ): FiniteAnimationSpec<T> = if (reducedMotion) {
        snap()
    } else {
        springGentle(visibilityThreshold)
    }
}

/**
 * App-wide CompositionLocal carrying whether reduced motion is active (`ANIMATOR_DURATION_SCALE <= 0`).
 * When `null` (previews or standalone roots), [rememberReducedMotion] reads the system setting directly.
 */
val LocalPcReducedMotion = compositionLocalOf<Boolean?> { null }

/**
 * Reads Android's global `ANIMATOR_DURATION_SCALE` setting safely.
 */
fun Context.isSystemReducedMotion(): Boolean = runCatching {
    val scale = Settings.Global.getFloat(
        contentResolver,
        Settings.Global.ANIMATOR_DURATION_SCALE,
        1f,
    )
    PcMotionMath.isReducedMotionScale(scale)
}.getOrDefault(false)

/**
 * Returns `true` when animations should degrade gracefully (instant snaps / static indicators).
 */
@Composable
fun rememberReducedMotion(): Boolean {
    val provided = LocalPcReducedMotion.current
    if (provided != null) return provided
    val context = LocalContext.current
    return remember(context) { context.isSystemReducedMotion() }
}

/**
 * Subtle tactile press-scale modifier with crisp spring release.
 *
 * - When [interactionSource] is supplied, observes `collectIsPressedAsState()` directly alongside
 *   `clickable` / `combinedClickable` with zero gesture interference and automatic scroll cancellation.
 * - When [interactionSource] is omitted, passively observes pointer down/up/scroll in
 *   [PointerEventPass.Initial] without consuming events so clicks and scrolls are never swallowed.
 */
fun Modifier.pcPressScale(
    interactionSource: InteractionSource? = null,
    pressedScale: Float = 0.97f,
    enabled: Boolean = true,
): Modifier = composed {
    if (!enabled) return@composed this
    val reducedMotion = rememberReducedMotion()
    if (reducedMotion) return@composed this

    val clampedTarget = PcMotionMath.clampPressScale(pressedScale)
    var pointerPressed by remember { mutableStateOf(false) }
    val pressed = if (interactionSource != null) {
        val collected by interactionSource.collectIsPressedAsState()
        collected
    } else {
        pointerPressed
    }
    val passiveModifier = if (interactionSource == null) {
        Modifier.pointerInput(Unit) {
            awaitPointerEventScope {
                var downX = 0f
                var downY = 0f
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    when (event.type) {
                        PointerEventType.Press -> {
                            val first = event.changes.firstOrNull()
                            if (first != null) {
                                downX = first.position.x
                                downY = first.position.y
                                pointerPressed = true
                            }
                        }
                        PointerEventType.Move -> {
                            if (pointerPressed) {
                                val first = event.changes.firstOrNull()
                                if (first == null || !first.pressed) {
                                    pointerPressed = false
                                } else {
                                    val dx = abs(first.position.x - downX)
                                    val dy = abs(first.position.y - downY)
                                    if (dx > 18f || dy > 18f) {
                                        pointerPressed = false
                                    }
                                }
                            }
                        }
                        PointerEventType.Release, PointerEventType.Exit -> {
                            pointerPressed = false
                        }
                        else -> Unit
                    }
                }
            }
        }
    } else {
        Modifier
    }

    val scale by animateFloatAsState(
        targetValue = if (pressed) clampedTarget else 1f,
        animationSpec = PcMotion.SpringSnappy,
        label = "pcPressScale",
    )
    this
        .then(passiveModifier)
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
}

/**
 * Tabular vertical slot-roll text for live metrics, GB counters, temperatures, and uptime.
 * Slides upward when numeric value rises and downward when it drops, clipped cleanly with
 * tabular numerals (`tnum`) to eliminate horizontal jitter.
 */
@Composable
fun RollingNumberText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    style: TextStyle = LocalTextStyle.current,
    maxLines: Int = 1,
    overflow: TextOverflow = TextOverflow.Ellipsis,
    textAlign: TextAlign? = null,
    label: String = "rollingNumber",
) {
    val reducedMotion = rememberReducedMotion()
    val resolvedStyle = remember(style) {
        if (style == TextStyle.Default) TabularNumStyle else style.tabular()
    }

    if (reducedMotion) {
        Text(
            text = text,
            color = color,
            style = resolvedStyle,
            maxLines = maxLines,
            overflow = overflow,
            softWrap = false,
            textAlign = textAlign,
            modifier = modifier,
        )
        return
    }

    val alignment = when (textAlign) {
        TextAlign.End, TextAlign.Right -> Alignment.CenterEnd
        TextAlign.Center -> Alignment.Center
        else -> Alignment.CenterStart
    }

    AnimatedContent(
        targetState = text,
        modifier = modifier,
        transitionSpec = {
            val trend = PcMotionMath.compareNumericTrend(initialState, targetState)
            val rollUp = trend >= 0
            val enterOffset: (Int) -> Int = { height ->
                val shift = (height * 0.55f).roundToInt().coerceAtLeast(1)
                if (rollUp) shift else -shift
            }
            val exitOffset: (Int) -> Int = { height ->
                val shift = (height * 0.55f).roundToInt().coerceAtLeast(1)
                if (rollUp) -shift else shift
            }
            ContentTransform(
                targetContentEnter = slideInVertically(
                    animationSpec = tween(durationMillis = PcMotion.RollDuration, easing = PcMotion.EaseOut),
                    initialOffsetY = enterOffset,
                ) + fadeIn(
                    animationSpec = tween(durationMillis = PcMotion.FadeFast, easing = PcMotion.EaseOut),
                ),
                initialContentExit = slideOutVertically(
                    animationSpec = tween(durationMillis = PcMotion.RollDuration, easing = PcMotion.EaseOut),
                    targetOffsetY = exitOffset,
                ) + fadeOut(
                    animationSpec = tween(durationMillis = PcMotion.FadeFast, easing = PcMotion.EaseIn),
                ),
                sizeTransform = SizeTransform(clip = true),
            )
        },
        contentAlignment = alignment,
        label = label,
    ) { value ->
        Text(
            text = value,
            color = color,
            style = resolvedStyle,
            maxLines = maxLines,
            overflow = overflow,
            softWrap = false,
            textAlign = textAlign,
        )
    }
}

/**
 * Subtle alpha/scale breathing status dot (e.g., live camera stream or restarting systemd unit).
 * Smoothly transitions color and settles cleanly to a solid dot when [breathing] becomes `false`
 * or when system reduced motion is enabled.
 */
@Composable
fun BreathingDot(
    color: Color,
    modifier: Modifier = Modifier,
    size: Dp = 7.dp,
    breathing: Boolean = true,
    minAlpha: Float = 0.42f,
    maxAlpha: Float = 1f,
    minScale: Float = 0.88f,
    maxScale: Float = 1.08f,
    durationMillis: Int = PcMotion.BreathDuration,
) {
    val reducedMotion = rememberReducedMotion()
    val animatedColor by animateColorAsState(
        targetValue = color,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeStandard, reducedMotion),
        label = "breathingDotColor",
    )
    val shouldBreathe = breathing && !reducedMotion
    val phase = if (shouldBreathe) {
        val transition = rememberInfiniteTransition(label = "breathingDot")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = durationMillis, easing = PcMotion.EaseStandard),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "breathingDotPhase",
        ).value
    } else {
        1f
    }

    val dotAlpha = if (shouldBreathe) minAlpha + (maxAlpha - minAlpha) * phase else 1f
    val dotScale = if (shouldBreathe) minScale + (maxScale - minScale) * phase else 1f

    Box(
        modifier = modifier
            .size(size)
            .graphicsLayer {
                alpha = dotAlpha
                scaleX = dotScale
                scaleY = dotScale
            }
            .clip(CircleShape)
            .background(animatedColor),
    )
}

/**
 * [PcTone] overload of [BreathingDot].
 */
@Composable
fun BreathingDot(
    tone: PcTone,
    modifier: Modifier = Modifier,
    size: Dp = 7.dp,
    breathing: Boolean = true,
    minAlpha: Float = 0.42f,
    maxAlpha: Float = 1f,
    minScale: Float = 0.88f,
    maxScale: Float = 1.08f,
    durationMillis: Int = PcMotion.BreathDuration,
) {
    BreathingDot(
        color = PcTheme.colors.toneForeground(tone),
        modifier = modifier,
        size = size,
        breathing = breathing,
        minAlpha = minAlpha,
        maxAlpha = maxAlpha,
        minScale = minScale,
        maxScale = maxScale,
        durationMillis = durationMillis,
    )
}

/**
 * Standard reduced-motion-aware visibility helper with crisp expand/fade transitions.
 */
@Composable
fun PcAnimatedVisibility(
    visible: Boolean,
    modifier: Modifier = Modifier,
    enter: EnterTransition = fadeIn(
        animationSpec = tween(durationMillis = PcMotion.FadeStandard, easing = PcMotion.EaseOut),
    ) + expandVertically(
        animationSpec = PcMotion.springGentle(),
    ),
    exit: ExitTransition = fadeOut(
        animationSpec = tween(durationMillis = PcMotion.FadeFast, easing = PcMotion.EaseIn),
    ) + shrinkVertically(
        animationSpec = PcMotion.springGentle(),
    ),
    label: String = "pcAnimatedVisibility",
    content: @Composable AnimatedVisibilityScope.() -> Unit,
) {
    val reducedMotion = rememberReducedMotion()
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = if (reducedMotion) EnterTransition.None else enter,
        exit = if (reducedMotion) ExitTransition.None else exit,
        label = label,
        content = content,
    )
}

/**
 * Smooth slide + fade visibility wrapper for inline status/error banners and floating toasts.
 *
 * - Set [floatingBottom] to `true` for floating bottom toasts (slides up from bottom without layout shift).
 * - Leave [floatingBottom] `false` for inline banners in scrollable lists (slides gently + expands vertically).
 */
@Composable
fun PcBannerVisibility(
    visible: Boolean,
    modifier: Modifier = Modifier,
    floatingBottom: Boolean = false,
    label: String = "pcBannerVisibility",
    content: @Composable AnimatedVisibilityScope.() -> Unit,
) {
    val reducedMotion = rememberReducedMotion()
    val enter = if (reducedMotion) {
        EnterTransition.None
    } else if (floatingBottom) {
        slideInVertically(
            animationSpec = tween(durationMillis = PcMotion.FadeStandard, easing = PcMotion.EaseOut),
            initialOffsetY = { (it * 0.45f).roundToInt() },
        ) + fadeIn(
            animationSpec = tween(durationMillis = PcMotion.FadeFast, easing = PcMotion.EaseOut),
        )
    } else {
        expandVertically(
            expandFrom = Alignment.Top,
            animationSpec = tween(durationMillis = PcMotion.FadeStandard, easing = PcMotion.EaseOut),
        ) + slideInVertically(
            animationSpec = tween(durationMillis = PcMotion.FadeStandard, easing = PcMotion.EaseOut),
            initialOffsetY = { -(it * 0.25f).roundToInt() },
        ) + fadeIn(
            animationSpec = tween(durationMillis = PcMotion.FadeFast, easing = PcMotion.EaseOut),
        )
    }
    val exit = if (reducedMotion) {
        ExitTransition.None
    } else if (floatingBottom) {
        slideOutVertically(
            animationSpec = tween(durationMillis = PcMotion.FadeFast, easing = PcMotion.EaseIn),
            targetOffsetY = { (it * 0.45f).roundToInt() },
        ) + fadeOut(
            animationSpec = tween(durationMillis = PcMotion.FadeFast, easing = PcMotion.EaseIn),
        )
    } else {
        shrinkVertically(
            shrinkTowards = Alignment.Top,
            animationSpec = tween(durationMillis = PcMotion.FadeFast, easing = PcMotion.EaseIn),
        ) + slideOutVertically(
            animationSpec = tween(durationMillis = PcMotion.FadeFast, easing = PcMotion.EaseIn),
            targetOffsetY = { -(it * 0.25f).roundToInt() },
        ) + fadeOut(
            animationSpec = tween(durationMillis = PcMotion.FadeFast, easing = PcMotion.EaseIn),
        )
    }

    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = enter,
        exit = exit,
        label = label,
        content = content,
    )
}

/**
 * Standard soft crossfade helper (default `180ms`) for skeleton/loading-to-content transitions.
 */
@Composable
fun <T> PcContentCrossfade(
    targetState: T,
    modifier: Modifier = Modifier,
    durationMillis: Int = PcMotion.CrossfadeSkeleton,
    label: String = "pcContentCrossfade",
    content: @Composable (T) -> Unit,
) {
    val reducedMotion = rememberReducedMotion()
    Crossfade(
        targetState = targetState,
        modifier = modifier,
        animationSpec = PcMotion.fadeSpec(durationMillis = durationMillis, reducedMotion = reducedMotion),
        label = label,
        content = content,
    )
}
