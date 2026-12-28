package com.neekhar.pccontrol.feature.places

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sqrt

// One world unit is one dp at 100%, equivalent to a CSS pixel in web/src/lib/placesBoard.ts.
internal const val BOARD_LIMIT = 50_000f

internal fun boardCoordinate(value: Float) =
    if (value.isFinite()) value.coerceIn(-BOARD_LIMIT, BOARD_LIMIT).roundToInt().toFloat() else 0f

internal data class BoardRect(val x: Float, val y: Float, val width: Float, val height: Float) {
    fun overlaps(other: BoardRect, gap: Float = 0f) =
        x < other.x + other.width + gap && other.x < x + width + gap &&
            y < other.y + other.height + gap && other.y < y + height + gap
}

private enum class Lattice(val width: Int, val height: Int, val stepX: Int, val stepY: Int, val side: Int) {
    Ticket(340, 180, 384, 236, -1),
    Polaroid(256, 410, 316, 462, 1);

    fun rect(x: Float, y: Float) = BoardRect(x, y, width.toFloat(), height.toFloat())
}

private val Place.lattice get() = if (status == PlaceStatus.Wanted) Lattice.Ticket else Lattice.Polaroid

// Match Math.imul and unsigned right shifts in seededUnit, including Int overflow.
private fun jitter(id: Long, salt: Int, radius: Int): Double {
    var h = (id.toInt() + salt * 0x27d4eb2d) * 0x165667b1
    h = (h xor (h ushr 15)) * 0x2c1b3c6d
    h = h xor (h ushr 12)
    return (h.toUInt().toDouble() / 0xffffffffL * 2 - 1) * radius
}

private data class Slot(val x: Int, val y: Int, val distance: Int, val angle: Double) {
    fun forPlace(place: Place) = place.lattice.rect(
        (x - place.lattice.width / 2 + jitter(place.id, 11, 10)).roundToInt().toFloat(),
        (y - place.lattice.height / 2 + jitter(place.id, 13, 8)).roundToInt().toFloat(),
    )
}

private fun Lattice.spiral(count: Int): List<Slot> {
    if (count == 0) return emptyList()
    var k = ceil(sqrt(count * 2.0)).toInt() + 1
    while (true) {
        val slots = mutableListOf<Slot>()
        val limit = minOf(k * stepX.toDouble(), k * stepY * 1.25)
        for (row in -k..k) for (col in 0..k + 1) {
            val off = col * stepX + abs(row) % 2 * (stepX / 2)
            val y = row * stepY
            val distance = hypot(off.toDouble(), y * 1.25).roundToInt()
            if (distance <= limit) {
                val angle = (atan2(y.toDouble(), off.toDouble()) + 2 * PI) % (2 * PI)
                slots += Slot(side * (stepX / 2 + 24 + off), y, distance, angle)
            }
        }
        if (slots.size >= count) return slots.sortedWith(compareBy(Slot::distance, Slot::angle)).take(count)
        k *= 2
    }
}

internal fun boardLayout(places: List<Place>): Map<Long, BoardRect> {
    val layout = mutableMapOf<Long, BoardRect>()
    val sorted = places.sortedBy { it.id }
    for (place in sorted) {
        if (place.boardX != null && place.boardY != null) {
            layout[place.id] = place.lattice.rect(place.boardX, place.boardY)
        }
    }
    val saved = layout.values.toList()
    for (kind in Lattice.entries) {
        val group = sorted.filter { it.lattice == kind }
        var slots = kind.spiral(group.size)
        val bumped = mutableListOf<Place>()
        // Even saved cards reserve their rank. Only displaced cards move to the outer rings.
        group.forEachIndexed { index, place ->
            if (place.id !in layout) {
                val rect = slots[index].forPlace(place)
                if (saved.any { it.overlaps(rect, 16f) }) bumped += place else layout[place.id] = rect
            }
        }
        var next = group.size
        for (place in bumped) {
            while (true) {
                if (next >= slots.size) slots = kind.spiral(maxOf(8, slots.size * 2))
                val rect = slots[next++].forPlace(place)
                if (layout.values.none { it.overlaps(rect, 16f) }) {
                    layout[place.id] = rect
                    break
                }
            }
        }
    }
    return layout
}

private fun clampZoom(z: Float) = if (z.isFinite()) z.coerceIn(.4f, 1.8f) else 1f

// Screen = world * zoom + translation. Camera and gesture coordinates are in dp.
internal data class BoardCamera(val x: Float = 0f, val y: Float = 0f, val zoom: Float = 1f) {
    fun zoomAt(factor: Float, px: Float, py: Float): BoardCamera {
        val z = clampZoom(zoom * factor)
        return BoardCamera(px - (px - x) * (z / zoom), py - (py - y) * (z / zoom), z)
    }

    fun pan(dx: Float, dy: Float) = copy(x = x + dx, y = y + dy)
}

internal fun fitCamera(rects: Collection<BoardRect>, width: Float, height: Float, pad: Float = 28f): BoardCamera {
    if (rects.isEmpty() || width <= 0 || height <= 0) return BoardCamera(width / 2, height / 2)
    val left = rects.minOf { it.x }
    val top = rects.minOf { it.y }
    val right = rects.maxOf { it.x + it.width }
    val bottom = rects.maxOf { it.y + it.height }
    val z = clampZoom(minOf(
        (width - 2 * pad) / maxOf(1f, right - left),
        (height - 2 * pad) / maxOf(1f, bottom - top),
        1f,
    ))
    return BoardCamera((width - (left + right) * z) / 2, (height - (top + bottom) * z) / 2, z)
}
