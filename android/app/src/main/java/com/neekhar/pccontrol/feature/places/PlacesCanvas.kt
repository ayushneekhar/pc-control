package com.neekhar.pccontrol.feature.places

import android.graphics.Paint
import android.os.SystemClock
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.neekhar.pccontrol.core.ui.rememberReducedMotion
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import kotlin.math.sqrt

@Composable
internal fun DottedPaper(camera: () -> BoardCamera = { BoardCamera() }) {
    val color = Dot
    val paint = remember(color) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color.toArgb()
            strokeCap = Paint.Cap.ROUND
        }
    }
    Canvas(Modifier.fillMaxSize()) {
        val cam = camera()
        val step = 24.dp.toPx() * cam.zoom
        paint.strokeWidth = 2 * maxOf(.75f, 1.25f * sqrt(cam.zoom)) * density
        // Reuse a single row of dots, even across the origin and at negative offsets.
        val columns = (size.width / step).toInt() + 3
        val row = FloatArray(columns * 2)
        val x = (cam.x * density + step / 2) % step
        for (i in 0 until columns) row[i * 2] = x + (i - 1) * step
        var y = (cam.y * density + step / 2) % step - step
        while (y < size.height + step) {
            for (i in 0 until columns) row[i * 2 + 1] = y
            drawContext.canvas.nativeCanvas.drawPoints(row, paint)
            y += step
        }
    }
}

internal class BoardViewport(initial: BoardCamera) {
    var camera by mutableStateOf(initial)
    var lifted by mutableStateOf<Long?>(null)
    var drag by mutableStateOf(Offset.Zero)
    var pinching by mutableStateOf(false)
    var target: Long? = null
    var animation: Job? = null
}

// This runs inside the card's clickable, after its children on the Main pass. A button
// consumed the down already, so only the rest of the card can arm a long press.
internal fun Modifier.dragTarget(viewport: BoardViewport?, id: Long): Modifier {
    if (viewport == null) return this
    return pointerInput(viewport, id) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            if (!down.isConsumed) viewport.target = id
        }
    }
}

private fun Modifier.boardGestures(
    viewport: BoardViewport,
    rects: State<Map<Long, BoardRect>>,
    onMove: (Long, PlacePatch) -> Unit,
) = pointerInput(viewport) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        viewport.animation?.cancel()
        viewport.target = null
        awaitPointerEvent(PointerEventPass.Final)
        val id = viewport.target
        val origin = id?.let { rects.value[it] }
        var transforming = false
        var dragging = false
        val deadline = down.uptimeMillis + 200L
        try {
            while (true) {
                val event = if (origin != null && !transforming && viewport.lifted == null) {
                    withTimeoutOrNull((deadline - SystemClock.uptimeMillis()).coerceAtLeast(1L)) {
                        awaitPointerEvent(PointerEventPass.Initial)
                    }
                } else awaitPointerEvent(PointerEventPass.Initial)
                if (event == null) {
                    viewport.lifted = id
                    continue
                }
                val active = event.changes.count { it.pressed }
                val first = event.changes.find { it.id == down.id }
                if (active == 0) {
                    if (transforming || viewport.lifted != null) event.changes.forEach { it.consume() }
                    if (dragging && id != null && origin != null && first != null) {
                        val delta = (first.position - down.position) / (density * viewport.camera.zoom)
                        onMove(id, PlacePatch(boardCoordinate(origin.x + delta.x), boardCoordinate(origin.y + delta.y)))
                    }
                    break
                }
                if (active >= 2) {
                    viewport.pinching = true
                    transforming = true
                    dragging = false
                    viewport.lifted = null
                    viewport.drag = Offset.Zero
                }
                val delta = (first?.position ?: down.position) - down.position
                if (!transforming && !dragging && delta.getDistance() > viewConfiguration.touchSlop) {
                    dragging = viewport.lifted != null
                    transforming = !dragging
                }
                if (dragging) {
                    viewport.drag = delta / density
                } else if (transforming) {
                    val center = event.calculateCentroid(useCurrent = false)
                    val pan = event.calculatePan() / density
                    if (center != Offset.Unspecified) {
                        viewport.camera = viewport.camera.zoomAt(event.calculateZoom(), center.x / density, center.y / density)
                            .pan(pan.x, pan.y)
                    }
                } else continue
                // Take over before click handlers see the movement or finger-up.
                event.changes.forEach { it.consume() }
            }
        } finally {
            viewport.lifted = null
            viewport.drag = Offset.Zero
            viewport.pinching = false
        }
    }
}

@Composable
internal fun <T : BoardCard> BoardCanvas(
    all: List<T>,
    visible: List<T>,
    filters: Any, // a new value refits the camera
    move: (Long, PlacePatch) -> Unit,
    focus: Long?, // a card that was just added: the camera travels to it once, then calls [focused]
    focused: () -> Unit,
    dock: @Composable (fit: (() -> Unit)?) -> Unit,
    card: @Composable (item: T, viewport: BoardViewport, lifted: Boolean) -> Unit,
) {
    val layout = remember(all) { boardLayout(all) }
    val rects = remember(visible, layout) { visible.associate { it.id to layout.getValue(it.id) } }
    val latestRects = rememberUpdatedState(rects)
    val reduced = rememberReducedMotion()
    val scope = rememberCoroutineScope()
    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds()) {
        val width = maxWidth.value
        val height = maxHeight.value
        val usable = (height - 66f).coerceAtLeast(1f)
        fun fit() = fitCamera(rects.values, width, usable, if (width < 600) 28f else 64f)
        val viewport = remember(width, height, filters, visible.isEmpty()) { BoardViewport(fit()) }
        fun glide(to: BoardCamera, millis: Int = 230) {
            viewport.animation?.cancel()
            val from = viewport.camera
            if (reduced) {
                viewport.camera = to
                return
            }
            viewport.animation = scope.launch {
                animate(0f, 1f, animationSpec = tween(millis)) { t, _ ->
                    viewport.camera = BoardCamera(
                        from.x + (to.x - from.x) * t, from.y + (to.y - from.y) * t,
                        from.zoom + (to.zoom - from.zoom) * t,
                    )
                }
            }
        }

        val added = focus?.let(rects::get)
        LaunchedEffect(viewport, focus, added) {
            if (added == null) return@LaunchedEffect
            glide(focusCamera(added, viewport.camera.zoom, width, usable), millis = 550)
            // Closing the keyboard can resize the board mid-way. That restarts this with the new size.
            viewport.animation?.join()
            focused()
        }

        // Cull in world space with some overscan. For most frames only the layers and dots change.
        val onScreen by remember(viewport, visible, rects) {
            derivedStateOf {
                val cam = viewport.camera
                val view = BoardRect(-cam.x / cam.zoom, -cam.y / cam.zoom, width / cam.zoom, height / cam.zoom)
                visible.filter { it.id == viewport.lifted || rects.getValue(it.id).overlaps(view, 100f) }
            }
        }
        Box(Modifier.fillMaxSize().boardGestures(viewport, latestRects, move)) {
            DottedPaper { viewport.camera }
            onScreen.forEach { item ->
                key(item.id) {
                    val rect = rects.getValue(item.id)
                    val lifted = viewport.lifted == item.id
                    val lift by animateFloatAsState(if (lifted && !reduced) 1.045f else 1f, tween(140), label = "Lift")
                    Box(Modifier.zIndex(if (lifted) 2f else if (item.pinned) 1f else 0f)
                        .wrapContentSize(Alignment.TopStart, unbounded = true)
                        .graphicsLayer {
                            val cam = viewport.camera
                            val offset = if (lifted) viewport.drag else Offset.Zero
                            transformOrigin = TransformOrigin(0f, 0f)
                            scaleX = cam.zoom * lift
                            scaleY = scaleX
                            translationX = (cam.x + rect.x * cam.zoom + offset.x) * density
                            translationY = (cam.y + rect.y * cam.zoom + offset.y) * density
                        }.size(rect.width.dp, rect.height.dp)) {
                        card(item, viewport, lifted)
                    }
                }
            }
        }
        ZoomChip(viewport, Modifier.align(Alignment.TopCenter).padding(top = 12.dp))
        Box(Modifier.align(Alignment.BottomCenter).padding(12.dp)) {
            dock(if (visible.isEmpty()) null else ({ glide(fit()) }))
        }
    }
}

/** The zoom level, only while two fingers are changing it. */
@Composable
private fun ZoomChip(viewport: BoardViewport, modifier: Modifier) {
    if (!viewport.pinching) return
    Text("${(viewport.camera.zoom * 100).roundToInt()}%", modifier.shadow(4.dp, CircleShape).background(CardPaper)
        .padding(horizontal = 12.dp, vertical = 6.dp), style = Typewriter, fontWeight = FontWeight.Bold)
}
