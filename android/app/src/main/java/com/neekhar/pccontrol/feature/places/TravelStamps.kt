package com.neekhar.pccontrol.feature.places

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Little hand-inked travel stamps for tickets: a warm tinted drawing with a crisp ink outline on a perforated
 * postage stamp. The same 24×24 drawings live in web/src/components/places/TravelStamp.tsx; keep them in step.
 */
@Immutable
private class Drawing(
    /** Shapes filled with the stamp's colour. */
    val tint: List<String>,
    /** Shapes filled with paper: windows, pillows, lamps. */
    val light: List<String> = emptyList(),
    /** Ink lines without a fill. */
    val line: List<String> = emptyList(),
    val rotate: Float = 0f,
)

private val Drawings = mapOf(
    TicketType.Train to Drawing(
        tint = listOf("M7 3h10a3 3 0 0 1 3 3v8.5a3 3 0 0 1-3 3H7a3 3 0 0 1-3-3V6a3 3 0 0 1 3-3Z"),
        light = listOf(
            "M7 6h10v4.5H7Z",
            "M8.5 12.6a1.1 1.1 0 1 1 0 2.2a1.1 1.1 0 1 1 0-2.2Z",
            "M15.5 12.6a1.1 1.1 0 1 1 0 2.2a1.1 1.1 0 1 1 0-2.2Z",
        ),
        line = listOf("M8 17.5 6 21M16 17.5l2 3.5M4.5 21h15"),
    ),
    TicketType.Flight to Drawing(
        tint = listOf(
            "M12 2.5c.9 0 1.5.9 1.5 2V10l7 4v2l-7-2.2V18l2 1.5V21L12 20l-3.5 1v-1.5l2-1.5v-4.2L3.5 16v-2l7-4V4.5c0-1.1.6-2 1.5-2Z",
        ),
        line = listOf("M12 5.2v1.6"),
        rotate = 45f,
    ),
    TicketType.Stay to Drawing(
        tint = listOf(
            "M3.5 12.5h14a3 3 0 0 1 3 3V17h-17Z",
            "M18.5 3a2.6 2.6 0 1 0 2.8 3.4a2.1 2.1 0 0 1-2.8-3.4Z",
        ),
        light = listOf("M6.5 9h3a1.75 1.75 0 0 1 0 3.5h-3a1.75 1.75 0 0 1 0-3.5Z"),
        line = listOf("M3.5 6v14.5M3.5 17h17v3.5"),
    ),
    TicketType.Bus to Drawing(
        tint = listOf("M6.5 3h11A2.5 2.5 0 0 1 20 5.5v11a1.5 1.5 0 0 1-1.5 1.5h-13A1.5 1.5 0 0 1 4 16.5v-11A2.5 2.5 0 0 1 6.5 3Z"),
        light = listOf(
            "M6.5 7h11v4.5h-11Z",
            "M8 13.5a1 1 0 1 1 0 2a1 1 0 1 1 0-2Z",
            "M16 13.5a1 1 0 1 1 0 2a1 1 0 1 1 0-2Z",
        ),
        line = listOf("M9.5 5h5M7 18v2.5M17 18v2.5M4 8H2.8M20 8h1.2"),
    ),
    TicketType.Activity to Drawing(
        tint = listOf(
            "M3.5 7.5A1.5 1.5 0 0 1 5 6h14a1.5 1.5 0 0 1 1.5 1.5v2.3a2.2 2.2 0 0 0 0 4.4v2.3A1.5 1.5 0 0 1 19 18H5a1.5 1.5 0 0 1-1.5-1.5v-2.3a2.2 2.2 0 0 0 0-4.4Z",
        ),
        light = listOf("M10 9.2l.85 1.75 1.9.27-1.38 1.34.33 1.9L10 13.55l-1.7.9.33-1.9-1.38-1.34 1.9-.27Z"),
        line = listOf("M15.5 7.5v1.4M15.5 11.3v1.4M15.5 15.1v1.4"),
        rotate = -12f,
    ),
    TicketType.Other to Drawing(
        tint = listOf("M12 21.5s-6.5-5.7-6.5-11.2a6.5 6.5 0 0 1 13 0c0 5.5-6.5 11.2-6.5 11.2Z"),
        light = listOf("M12 7.8a2.5 2.5 0 1 1 0 5a2.5 2.5 0 1 1 0-5Z"),
    ),
)

/** Each kind of ticket gets its own ink: teal trains, terracotta flights, ochre stays, sage buses. */
private fun stampColor(type: TicketType): Color = when (type) {
    TicketType.Train -> Color(0xFF3F7F86)
    TicketType.Flight -> Color(0xFFC4623F)
    TicketType.Stay -> Color(0xFFC98F2B)
    TicketType.Bus -> Color(0xFF6F9363)
    TicketType.Activity -> Color(0xFF4A5F86)
    TicketType.Other -> Color(0xFF9A7B5C)
}

/** The stamp's colour, a touch lighter on dark paper so it still reads. */
@Composable
internal fun stampTint(type: TicketType): Color {
    val base = stampColor(type)
    return if (Ink.luminance() > .5f) lerp(base, Color.White, .22f) else base
}

private fun drawing(type: TicketType, tint: Color, paper: Color, ink: Color): ImageVector {
    val d = Drawings.getValue(type)
    return ImageVector.Builder("stamp-${type.wire}", 24.dp, 24.dp, 24f, 24f).apply {
        addGroup(rotate = d.rotate, pivotX = 12f, pivotY = 12f)
        fun add(path: String, fill: Color?) = addPath(
            addPathNodes(path),
            fill = fill?.let(::SolidColor),
            stroke = SolidColor(ink),
            strokeLineWidth = 1.5f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        )
        d.tint.forEach { add(it, tint) }
        d.light.forEach { add(it, paper) }
        d.line.forEach { add(it, null) }
        clearGroup()
    }.build()
}

/** Just the drawing, for places with no room for a stamp. */
@Composable
internal fun TravelGlyph(type: TicketType, modifier: Modifier = Modifier, size: Dp = 22.dp) {
    val tint = stampTint(type)
    val paper = CardPaper
    val ink = Ink
    val vector = remember(type, tint, paper, ink) { drawing(type, tint, paper, ink) }
    Image(rememberVectorPainter(vector), null, modifier.size(size))
}

/**
 * The drawing on a small postage stamp: a pale wash of its colour, a scalloped edge punched in the [edge] colour
 * (whatever the stamp sits on) and a dashed frame, tipped by [tilt] degrees like one stuck on by hand.
 */
@Composable
internal fun TravelStamp(type: TicketType, modifier: Modifier = Modifier, size: Dp = 44.dp, tilt: Float = 0f, edge: Color = CardPaper) {
    val tint = stampTint(type)
    Box(
        modifier.size(size).rotate(tilt).drawBehind {
            val hole = 1.6.dp.toPx()
            drawRect(tint.copy(alpha = .16f))
            // Perforations: paper-coloured bites along every side.
            val count = 7
            val step = this.size.width / count
            for (i in 0..count) {
                val p = i * step
                drawCircle(edge, hole, Offset(p, 0f))
                drawCircle(edge, hole, Offset(p, this.size.height))
                drawCircle(edge, hole, Offset(0f, p))
                drawCircle(edge, hole, Offset(this.size.width, p))
            }
            val inset = 4.dp.toPx()
            drawRoundRect(
                tint.copy(alpha = .55f), Offset(inset, inset), Size(this.size.width - 2 * inset, this.size.height - 2 * inset),
                CornerRadius(2.dp.toPx()),
                style = Stroke(1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 2.dp.toPx()))),
            )
        },
        contentAlignment = Alignment.Center,
    ) {
        TravelGlyph(type, size = size * .58f)
    }
}

/** A gentle, stable tilt for a stamp: the same ticket always sits at the same angle. */
internal fun stampTilt(id: Long): Float = ((id * 37 % 7) - 3).toFloat()
