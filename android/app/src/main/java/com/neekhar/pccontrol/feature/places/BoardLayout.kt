package com.neekhar.pccontrol.feature.places

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.floor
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

/**
 * Card sizes and the grid each kind spirals out on: wishes to the left of the origin, memories to the right.
 * Kinds are placed in this order, and a later one works around the cards already on its side.
 */
enum class Lattice(val width: Int, val height: Int, val stepX: Int, val stepY: Int, val side: Int) {
    Ticket(340, 180, 384, 236, -1),
    Polaroid(256, 410, 316, 462, 1),
    Poster(216, 436, 276, 488, 1),
    Keepsake(256, 192, 316, 244, 1),   // a visited place without a photo
    Postcard(340, 216, 384, 268, -1),  // an activity idea
    Snapshot(300, 372, 352, 424, 1),   // a done activity with a photo
    Postmarked(340, 216, 384, 268, 1), // a done activity without one
    Boarding(320, 350, 364, 402, 1),   // a trip's boarding pass with a cover photo
    Stub(320, 260, 364, 312, -1);      // a trip's boarding pass without one

    internal fun rect(x: Float, y: Float) = BoardRect(x, y, width.toFloat(), height.toFloat())
}

/** Anything that can be pinned to the canvas. */
interface BoardCard {
    val id: Long
    val pinned: Boolean
    val boardX: Float?
    val boardY: Float?
    val lattice: Lattice
}

/** The only parts of a card that [boardLayout] looks at, so an edit to anything else can keep the old layout. */
internal data class BoardSpot(
    override val id: Long,
    override val boardX: Float?,
    override val boardY: Float?,
    override val lattice: Lattice,
) : BoardCard {
    override val pinned get() = false
}

internal fun List<BoardCard>.spots(): List<BoardSpot> = map { BoardSpot(it.id, it.boardX, it.boardY, it.lattice) }

// Match Math.imul and unsigned right shifts in seededUnit, including Int overflow.
private fun jitter(id: Long, salt: Int, radius: Int): Double {
    var h = (id.toInt() + salt * 0x27d4eb2d) * 0x165667b1
    h = (h xor (h ushr 15)) * 0x2c1b3c6d
    h = h xor (h ushr 12)
    return (h.toUInt().toDouble() / 0xffffffffL * 2 - 1) * radius
}

private data class Slot(val x: Int, val y: Int, val distance: Int, val angle: Double) {
    fun forCard(card: BoardCard) = card.lattice.rect(
        (x - card.lattice.width / 2 + jitter(card.id, 11, 10)).roundToInt().toFloat(),
        (y - card.lattice.height / 2 + jitter(card.id, 13, 8)).roundToInt().toFloat(),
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

internal fun boardLayout(cards: List<BoardCard>): Map<Long, BoardRect> {
    val layout = mutableMapOf<Long, BoardRect>()
    val sorted = cards.sortedBy { it.id }
    for (card in sorted) {
        val x = card.boardX
        val y = card.boardY
        if (x != null && y != null) layout[card.id] = card.lattice.rect(x, y)
    }
    val saved = layout.values.toList()
    for (kind in Lattice.entries) {
        val group = sorted.filter { it.lattice == kind }
        // An earlier kind on the same side has already taken some of these spots.
        val shared = sorted.any { it.lattice < kind && it.lattice.side == kind.side }
        val taken = if (shared) layout.values.toList() else saved
        var slots = kind.spiral(group.size)
        val bumped = mutableListOf<BoardCard>()
        // Even saved cards reserve their rank. Only displaced cards move to the outer rings.
        group.forEachIndexed { index, card ->
            if (card.id !in layout) {
                val rect = slots[index].forCard(card)
                if (taken.any { it.overlaps(rect, 16f) }) bumped += card else layout[card.id] = rect
            }
        }
        var next = group.size
        for (card in bumped) {
            while (true) {
                if (next >= slots.size) slots = kind.spiral(maxOf(8, slots.size * 2))
                val rect = slots[next++].forCard(card)
                if (layout.values.none { it.overlaps(rect, 16f) }) {
                    layout[card.id] = rect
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

private const val OVERSCAN = 160f
private const val MOUNT_CELL = 256f

/**
 * The part of the world whose cards stay composed: the screen and some overscan, widened to whole cells. It is
 * therefore the same rect for most pan frames, and cards are mounted a few at a time before they scroll in.
 */
internal fun BoardCamera.mountArea(width: Float, height: Float): BoardRect {
    val left = floor((-x / zoom - OVERSCAN) / MOUNT_CELL) * MOUNT_CELL
    val top = floor((-y / zoom - OVERSCAN) / MOUNT_CELL) * MOUNT_CELL
    val right = ceil(((width - x) / zoom + OVERSCAN) / MOUNT_CELL) * MOUNT_CELL
    val bottom = ceil(((height - y) / zoom + OVERSCAN) / MOUNT_CELL) * MOUNT_CELL
    return BoardRect(left, top, right - left, bottom - top)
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

/** Centres one card, close enough to read whatever the zoom was before. */
internal fun focusCamera(rect: BoardRect, zoom: Float, width: Float, height: Float, pad: Float = 28f): BoardCamera {
    val room = minOf((width - 2 * pad) / rect.width, (height - 2 * pad) / rect.height)
    val z = clampZoom(minOf(zoom.coerceIn(.9f, 1.1f), room))
    return BoardCamera(width / 2 - (rect.x + rect.width / 2) * z, height / 2 - (rect.y + rect.height / 2) * z, z)
}
