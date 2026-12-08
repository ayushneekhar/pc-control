package com.neekhar.pccontrol.feature.tvremote

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.neekhar.pccontrol.core.ui.PcMotion
import com.neekhar.pccontrol.core.ui.rememberReducedMotion

/**
 * Pure-Kotlin helpers for TV remote tactile feedback and Now Playing mini equalizer motion
 * (unit-tested on JVM without Android framework dependencies).
 */
object TvRemoteMotionMath {
    private val PAUSED_BAR_FRACTIONS = floatArrayOf(0.32f, 0.48f, 0.28f)
    private val STATIC_PLAYING_BAR_FRACTIONS = floatArrayOf(0.50f, 0.90f, 0.64f)

    /**
     * Resolves a normalized equalizer bar height in `[0.2f, 1.0f]` for bar [barIndex] (`0..2`).
     * - When [isPlaying] is `false`, returns a calm resting bar level.
     * - When [reducedMotion] is `true` while playing, returns a balanced static playing level.
     * - Otherwise interpolates smoothly between `[minFraction, maxFraction]` using [phase] in `[0, 1]`.
     */
    fun equalizerBarFraction(
        barIndex: Int,
        isPlaying: Boolean,
        reducedMotion: Boolean,
        phase: Float,
    ): Float {
        val idx = barIndex.coerceIn(0, 2)
        if (!isPlaying) return PAUSED_BAR_FRACTIONS[idx]
        if (reducedMotion) return STATIC_PLAYING_BAR_FRACTIONS[idx]
        val clampedPhase = if (phase.isFinite()) phase.coerceIn(0f, 1f) else 0.5f
        val minH = when (idx) {
            0 -> 0.24f
            1 -> 0.34f
            else -> 0.22f
        }
        val maxH = when (idx) {
            0 -> 0.86f
            1 -> 1.00f
            else -> 0.78f
        }
        return minH + (maxH - minH) * clampedPhase
    }

    /**
     * Computes a restrained directional nudge `(dx, dy)` in dp for D-pad direction keys
     * when pressed so each direction feels physically depressed along its axis.
     */
    fun dpadPressNudgeDp(
        keyCode: String,
        pressed: Boolean,
        reducedMotion: Boolean,
        magnitudeDp: Float = 1.8f,
    ): Pair<Float, Float> {
        if (!pressed || reducedMotion || !magnitudeDp.isFinite()) return 0f to 0f
        val d = magnitudeDp.coerceIn(0f, 3f)
        return when (keyCode) {
            "DPAD_UP" -> 0f to -d
            "DPAD_DOWN" -> 0f to d
            "DPAD_LEFT" -> -d to 0f
            "DPAD_RIGHT" -> d to 0f
            else -> 0f to 0f
        }
    }

    /**
     * Computes radial press feedback `(radiusFraction, alpha)` for tactile remote controls
     * from a normalized [pressProgress] in `[0f, 1f]`.
     */
    fun radialPressEnvelope(
        pressProgress: Float,
        maxAlpha: Float = 0.24f,
    ): Pair<Float, Float> {
        val p = if (pressProgress.isFinite()) pressProgress.coerceIn(0f, 1f) else 0f
        if (p <= 0.001f) return 0f to 0f
        val radiusFrac = 0.32f + 0.68f * p
        val alpha = (maxAlpha.coerceIn(0f, 0.5f)) * p
        return radiusFrac to alpha
    }
}

/**
 * Subtle 3-bar mini equalizer indicator for [TvNowPlayingBar].
 * Gently oscillates while [playing] is true, settles calmly to resting heights when paused,
 * and stays static under system reduced motion.
 */
@Composable
fun TvMiniEqualizerBars(
    playing: Boolean,
    playingColor: Color,
    pausedColor: Color,
    modifier: Modifier = Modifier,
    width: Dp = 13.dp,
    height: Dp = 11.dp,
) {
    val reducedMotion = rememberReducedMotion()
    val animateBars = playing && !reducedMotion

    val barColor by animateColorAsState(
        targetValue = if (playing) playingColor else pausedColor,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeStandard, reducedMotion),
        label = "eqBarColor",
    )

    val phase0: Float
    val phase1: Float
    val phase2: Float
    if (animateBars) {
        val transition = rememberInfiniteTransition(label = "tvNowPlayingEq")
        phase0 = transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 520, easing = PcMotion.EaseStandard),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "eqPhase0",
        ).value
        phase1 = transition.animateFloat(
            initialValue = 1f,
            targetValue = 0f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 660, easing = PcMotion.EaseStandard),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "eqPhase1",
        ).value
        phase2 = transition.animateFloat(
            initialValue = 0.25f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 440, easing = PcMotion.EaseStandard),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "eqPhase2",
        ).value
    } else {
        phase0 = 0.5f
        phase1 = 0.5f
        phase2 = 0.5f
    }

    val target0 = TvRemoteMotionMath.equalizerBarFraction(0, playing, reducedMotion, phase0)
    val target1 = TvRemoteMotionMath.equalizerBarFraction(1, playing, reducedMotion, phase1)
    val target2 = TvRemoteMotionMath.equalizerBarFraction(2, playing, reducedMotion, phase2)

    val h0 by animateFloatAsState(
        targetValue = target0,
        animationSpec = if (animateBars) PcMotion.floatSpec(90, false) else PcMotion.floatSpec(PcMotion.FadeStandard, reducedMotion),
        label = "eqBar0",
    )
    val h1 by animateFloatAsState(
        targetValue = target1,
        animationSpec = if (animateBars) PcMotion.floatSpec(90, false) else PcMotion.floatSpec(PcMotion.FadeStandard, reducedMotion),
        label = "eqBar1",
    )
    val h2 by animateFloatAsState(
        targetValue = target2,
        animationSpec = if (animateBars) PcMotion.floatSpec(90, false) else PcMotion.floatSpec(PcMotion.FadeStandard, reducedMotion),
        label = "eqBar2",
    )

    Canvas(modifier = modifier.size(width = width, height = height)) {
        val barCount = 3
        val gapPx = 2.dp.toPx()
        val barWidthPx = ((size.width - gapPx * (barCount - 1)) / barCount).coerceAtLeast(1.5.dp.toPx())
        val radius = CornerRadius(barWidthPx / 2f, barWidthPx / 2f)
        val heights = floatArrayOf(h0, h1, h2)
        for (i in 0 until barCount) {
            val barH = (size.height * heights[i].coerceIn(0.18f, 1f)).coerceAtLeast(barWidthPx)
            val left = i * (barWidthPx + gapPx)
            val top = size.height - barH
            drawRoundRect(
                color = barColor,
                topLeft = Offset(left, top),
                size = Size(barWidthPx, barH),
                cornerRadius = radius,
            )
        }
    }
}

/**
 * Draws a soft expanding radial press highlight over tactile TV remote buttons (D-pad, OK,
 * transport, volume) so presses give immediate physical confirmation without visual noise.
 */
fun Modifier.tvRadialPressOverlay(
    pressed: Boolean,
    color: Color,
    maxAlpha: Float = 0.24f,
): Modifier = composed {
    val reducedMotion = rememberReducedMotion()
    val progress by animateFloatAsState(
        targetValue = if (pressed) 1f else 0f,
        animationSpec = if (reducedMotion) {
            PcMotion.fadeSpec(0, reducedMotion = true)
        } else if (pressed) {
            PcMotion.floatSpec(durationMillis = 110, reducedMotion = false)
        } else {
            PcMotion.floatSpec(durationMillis = 200, reducedMotion = false)
        },
        label = "tvRadialPress",
    )

    this.drawWithContent {
        drawContent()
        val (radiusFrac, alpha) = TvRemoteMotionMath.radialPressEnvelope(progress, maxAlpha)
        if (alpha > 0.002f && size.minDimension > 0f) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val maxRadius = (maxOf(size.width, size.height) * 0.65f).coerceAtLeast(1f)
            val radius = (maxRadius * radiusFrac).coerceAtLeast(1f)
            drawRect(
                brush = Brush.radialGradient(
                    colors = listOf(
                        color.copy(alpha = alpha),
                        color.copy(alpha = alpha * 0.35f),
                        Color.Transparent,
                    ),
                    center = center,
                    radius = radius,
                ),
            )
        }
    }
}
