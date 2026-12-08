package com.neekhar.pccontrol.feature.system

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.PriorityHigh
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.ui.PcMotion
import com.neekhar.pccontrol.core.ui.rememberReducedMotion
import kotlin.math.max
import kotlin.math.min

@Composable
fun vitalsProgressTrackColor(): Color = LocalPcColors.current.meterTrack

fun vitalsProgressFraction(percent: Double): Float {
    if (!percent.isFinite() || percent <= 0.0) return 0f
    return (percent / 100.0).toFloat().coerceIn(0.04f, 1f)
}

data class SparklineSeries(
    val values: List<Double?>,
    val color: Color,
    val strokeWidthDp: Float = 2f,
)

/**
 * Auto-scales the CPU sparkline Y-axis ceiling to `max(20, peak * 1.2)` so low/idle
 * telemetry shows living detail instead of a flat line along the bottom.
 */
fun computeCpuSparklineMax(values: List<Double?>, maxPoints: Int = 60): Double {
    val peak = values
        .takeLast(maxPoints)
        .filterNotNull()
        .filter { it.isFinite() && it >= 0.0 }
        .maxOrNull() ?: 0.0
    return max(20.0, peak * 1.2)
}

/**
 * Linearly interpolates between a previous sparkline series snapshot [from] and the latest [to]
 * series by [fraction] (`0f..1f`), safely handling null/non-finite samples and changing lengths.
 */
fun interpolateSparklineSamples(
    from: List<Double?>,
    to: List<Double?>,
    fraction: Float,
): List<Double?> {
    if (to.isEmpty()) return emptyList()
    val t = if (fraction.isFinite()) fraction.coerceIn(0f, 1f) else 1f
    if (t >= 0.999f || from.isEmpty()) return to
    val fromLast = (from.size - 1).coerceAtLeast(0)
    val toLast = (to.size - 1).coerceAtLeast(1)
    return List(to.size) { i ->
        val target = to[i]
        if (target == null || !target.isFinite()) {
            null
        } else {
            val mappedIdx = if (from.size == to.size) {
                i
            } else {
                ((i.toLong() * fromLast) / toLast).toInt().coerceIn(0, fromLast)
            }
            val start = from[mappedIdx]
            if (start == null || !start.isFinite()) {
                target
            } else {
                start + (target - start) * t.toDouble()
            }
        }
    }
}

/**
 * Smooth anti-aliased Jetpack Compose Canvas sparkline with eased Y-axis scaling and fluid
 * sample interpolation on live poll updates. No gradients or glow, adhering strictly to DESIGN.md.
 */
@Composable
fun VitalsSparkline(
    series: List<SparklineSeries>,
    baselineColor: Color,
    dotColor: Color,
    modifier: Modifier = Modifier,
    maxValue: Double? = null,
    height: Dp = 44.dp,
    maxPoints: Int = 60,
) {
    val reducedMotion = rememberReducedMotion()
    val trimmed = remember(series, maxPoints) {
        series.map { s -> s.copy(values = s.values.takeLast(maxPoints)) }
    }
    val targetMax = remember(trimmed, maxValue) {
        (maxValue ?: max(
            1.0,
            trimmed.flatMap { it.values }.filterNotNull().filter { it.isFinite() }.maxOrNull() ?: 1.0,
        )).coerceAtLeast(1.0)
    }
    val animatedMax by animateFloatAsState(
        targetValue = targetMax.toFloat(),
        animationSpec = PcMotion.floatSpec(durationMillis = 360, reducedMotion = reducedMotion),
        label = "vitals_sparkline_max",
    )

    val targetValues = remember(trimmed) { trimmed.map { it.values } }
    var fromValues by remember { mutableStateOf(targetValues) }
    var lastTargetValues by remember { mutableStateOf(targetValues) }
    val morphProgress = remember { Animatable(1f) }

    LaunchedEffect(targetValues, reducedMotion) {
        if (reducedMotion || lastTargetValues == targetValues) {
            fromValues = targetValues
            lastTargetValues = targetValues
            morphProgress.snapTo(1f)
            return@LaunchedEffect
        }
        val currentProgress = morphProgress.value
        val snapshot = lastTargetValues.mapIndexed { idx, prevTo ->
            val prevFrom = fromValues.getOrNull(idx).orEmpty()
            interpolateSparklineSamples(prevFrom, prevTo, currentProgress)
        }
        fromValues = snapshot
        lastTargetValues = targetValues
        morphProgress.snapTo(0f)
        morphProgress.animateTo(
            targetValue = 1f,
            animationSpec = tween(durationMillis = 340, easing = PcMotion.EaseOut),
        )
    }

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(height),
    ) {
        val w = size.width
        val h = size.height
        if (w <= 2f || h <= 2f) return@Canvas

        val padY = 4.dp.toPx()
        val padX = 3.dp.toPx()
        val plotW = (w - padX * 2f).coerceAtLeast(1f)
        val plotH = (h - padY * 2f).coerceAtLeast(1f)

        // Subtle midline & baseline hairlines
        drawLine(
            color = baselineColor.copy(alpha = 0.55f),
            start = Offset(0f, h - padY),
            end = Offset(w, h - padY),
            strokeWidth = 1f,
        )
        drawLine(
            color = baselineColor.copy(alpha = 0.3f),
            start = Offset(0f, padY + plotH * 0.5f),
            end = Offset(w, padY + plotH * 0.5f),
            strokeWidth = 1f,
        )

        val computedMax = animatedMax.toDouble().coerceAtLeast(1.0)
        val progress = morphProgress.value

        trimmed.forEachIndexed { seriesIdx, s ->
            val vals = if (reducedMotion || progress >= 0.999f) {
                s.values
            } else {
                interpolateSparklineSamples(
                    from = fromValues.getOrNull(seriesIdx).orEmpty(),
                    to = s.values,
                    fraction = progress,
                )
            }
            if (vals.isEmpty()) return@forEachIndexed
            val count = vals.size
            val stepX = if (count > 1) plotW / (count - 1).toFloat() else 0f

            val path = Path()
            var prevPoint: Offset? = null
            var lastValidPoint: Offset? = null

            for (i in vals.indices) {
                val raw = vals[i]
                if (raw == null || !raw.isFinite()) {
                    prevPoint = null
                    continue
                }
                val norm = (min(max(0.0, raw), computedMax) / computedMax).toFloat()
                val x = if (count == 1) padX + plotW else padX + i * stepX
                val y = padY + plotH * (1f - norm)
                val pt = Offset(x, y)

                if (prevPoint == null) {
                    path.moveTo(pt.x, pt.y)
                } else {
                    val midX = (prevPoint.x + pt.x) * 0.5f
                    val midY = (prevPoint.y + pt.y) * 0.5f
                    path.quadraticTo(prevPoint.x, prevPoint.y, midX, midY)
                    if (i == vals.lastIndex || vals.getOrNull(i + 1) == null) {
                        path.lineTo(pt.x, pt.y)
                    }
                }
                prevPoint = pt
                lastValidPoint = pt
            }

            drawPath(
                path = path,
                color = s.color,
                style = Stroke(
                    width = s.strokeWidthDp.dp.toPx(),
                    cap = StrokeCap.Round,
                    join = StrokeJoin.Round,
                ),
            )

            // Emphasize live latest sample on primary series
            if (seriesIdx == 0 && lastValidPoint != null) {
                drawCircle(
                    color = dotColor,
                    radius = 2.75.dp.toPx(),
                    center = lastValidPoint,
                )
            }
        }
    }
}

@Composable
fun VitalsProgressBar(
    percent: Double,
    fillColor: Color,
    modifier: Modifier = Modifier,
    trackColor: Color = vitalsProgressTrackColor(),
    height: Dp = 4.dp,
) {
    val reducedMotion = rememberReducedMotion()
    val hasFill = percent.isFinite() && percent > 0.0
    val target = vitalsProgressFraction(percent)
    val animated by animateFloatAsState(
        targetValue = target,
        animationSpec = PcMotion.floatSpec(PcMotion.MeterDuration, reducedMotion),
        label = "vitals_bar",
    )
    val animatedFill by animateColorAsState(
        targetValue = fillColor,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeStandard, reducedMotion),
        label = "vitals_bar_color",
    )
    val shape = RoundedCornerShape(height)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .clip(shape)
            .background(trackColor),
    ) {
        if (animated > 0.001f) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(animated)
                    .defaultMinSize(minWidth = if (hasFill) 6.dp else 0.dp)
                    .fillMaxHeight()
                    .clip(shape)
                    .background(animatedFill),
            )
        }
    }
}

@Composable
fun PerCoreCpuStrip(
    perCpu: List<Double>,
    trackColor: Color,
    normalColor: Color,
    warnColor: Color,
    modifier: Modifier = Modifier,
    height: Dp = 10.dp,
) {
    if (perCpu.isEmpty()) return
    val reducedMotion = rememberReducedMotion()
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(height),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        perCpu.forEach { load ->
            val targetFraction = (load / 100.0).toFloat().coerceIn(0.08f, 1f)
            val animatedFraction by animateFloatAsState(
                targetValue = targetFraction,
                animationSpec = PcMotion.floatSpec(PcMotion.MeterDuration, reducedMotion),
                label = "per_core_bar",
            )
            val animatedBarColor by animateColorAsState(
                targetValue = if (load >= 80.0) warnColor else normalColor,
                animationSpec = PcMotion.fadeSpec(PcMotion.FadeStandard, reducedMotion),
                label = "per_core_color",
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(3.dp))
                    .background(trackColor),
                contentAlignment = Alignment.BottomCenter,
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .fillMaxHeight(animatedFraction)
                        .clip(RoundedCornerShape(3.dp))
                        .background(animatedBarColor),
                )
            }
        }
    }
}

/**
 * Native Jetpack Compose Canvas status ring showing healthy ratio vs problems
 * with a clean centered glyph. No gradients, no glow.
 */
@Composable
fun ServicesStatusRing(
    runningCount: Int,
    totalCount: Int,
    problemCount: Int,
    ringColor: Color,
    trackColor: Color,
    okColor: Color,
    modifier: Modifier = Modifier,
    size: Dp = 42.dp,
) {
    val reducedMotion = rememberReducedMotion()
    val targetHealthyRatio = if (totalCount > 0) {
        (runningCount.toFloat() / totalCount.toFloat()).coerceIn(0f, 1f)
    } else if (problemCount == 0) {
        1f
    } else {
        0f
    }
    val animatedHealthyRatio by animateFloatAsState(
        targetValue = targetHealthyRatio,
        animationSpec = PcMotion.floatSpec(durationMillis = 360, reducedMotion = reducedMotion),
        label = "services_ring_ratio",
    )
    val animatedRingColor by animateColorAsState(
        targetValue = ringColor,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeStandard, reducedMotion),
        label = "services_ring_color",
    )

    Box(
        modifier = modifier.size(size),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            val strokePx = 2.75.dp.toPx()
            val inset = strokePx / 2f
            val arcSize = Size(this.size.width - strokePx, this.size.height - strokePx)
            val topLeft = Offset(inset, inset)

            // Base track
            drawArc(
                color = trackColor,
                startAngle = 0f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokePx, cap = StrokeCap.Round),
            )

            if (problemCount == 0) {
                drawArc(
                    color = animatedRingColor,
                    startAngle = -90f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round),
                )
            } else {
                val okSweep = (animatedHealthyRatio * 360f).coerceIn(0f, 330f)
                if (okSweep > 4f) {
                    drawArc(
                        color = okColor.copy(alpha = 0.45f),
                        startAngle = -90f,
                        sweepAngle = okSweep,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = strokePx, cap = StrokeCap.Round),
                    )
                }
                val problemSweep = (360f - okSweep).coerceAtLeast(36f)
                drawArc(
                    color = animatedRingColor,
                    startAngle = -90f + okSweep,
                    sweepAngle = problemSweep,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round),
                )
            }
        }

        Icon(
            imageVector = if (problemCount == 0) Icons.Rounded.Check else Icons.Rounded.PriorityHigh,
            contentDescription = if (problemCount == 0) "All services healthy" else "$problemCount problems",
            tint = animatedRingColor,
            modifier = Modifier.size(19.dp),
        )
    }
}
