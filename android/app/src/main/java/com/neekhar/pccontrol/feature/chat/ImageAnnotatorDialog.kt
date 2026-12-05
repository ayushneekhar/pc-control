package com.neekhar.pccontrol.feature.chat

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.RectF
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BorderColor
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.NorthEast
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Undo
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.ui.pcHoverHighlight
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Paint as AndroidPaint
import android.graphics.Path as AndroidPath

enum class AnnotatorTool(val label: String, val icon: ImageVector) {
    FREEHAND("Draw", Icons.Rounded.Edit),
    ARROW("Arrow", Icons.Rounded.NorthEast),
    CIRCLE("Circle", Icons.Rounded.RadioButtonUnchecked),
    HIGHLIGHT("Highlight", Icons.Rounded.BorderColor),
}

private data class AnnotationStroke(
    val tool: AnnotatorTool,
    val color: Color,
    val widthFraction: Float, // relative to min(bitmapWidth, bitmapHeight)
    val points: List<Offset>, // normalized 0f..1f inside image rect
)

private val ANNOTATOR_PALETTE = listOf(
    Color(0xFF3DDC97), // Mint
    Color(0xFFEF4444), // Red
    Color(0xFFF59E0B), // Amber
    Color(0xFFFFFFFF), // White
)

private data class ImageDrawBounds(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
) {
    fun toNormalized(canvasPoint: Offset): Offset {
        if (width <= 0f || height <= 0f) return Offset.Zero
        val nx = ((canvasPoint.x - left) / width).coerceIn(0f, 1f)
        val ny = ((canvasPoint.y - top) / height).coerceIn(0f, 1f)
        return Offset(nx, ny)
    }

    fun toCanvas(norm: Offset): Offset = Offset(
        x = left + norm.x * width,
        y = top + norm.y * height,
    )
}

private fun computeFitBounds(canvasSize: IntSize, bitmapWidth: Int, bitmapHeight: Int): ImageDrawBounds {
    if (canvasSize.width <= 0 || canvasSize.height <= 0 || bitmapWidth <= 0 || bitmapHeight <= 0) {
        return ImageDrawBounds(0f, 0f, 0f, 0f)
    }
    val cw = canvasSize.width.toFloat()
    val ch = canvasSize.height.toFloat()
    val scale = min(cw / bitmapWidth.toFloat(), ch / bitmapHeight.toFloat())
    val drawW = bitmapWidth * scale
    val drawH = bitmapHeight * scale
    return ImageDrawBounds(
        left = (cw - drawW) / 2f,
        top = (ch - drawH) / 2f,
        width = drawW,
        height = drawH,
    )
}

@Composable
fun ImageAnnotatorDialog(
    attachment: ChatAttachment,
    loadBytes: suspend () -> ByteArray,
    onSaveAnnotated: (PickedLocalFile) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()

    var sourceBitmap by remember(attachment.id) { mutableStateOf<Bitmap?>(null) }
    var loading by remember(attachment.id) { mutableStateOf(true) }
    var loadError by remember(attachment.id) { mutableStateOf<String?>(null) }
    var saving by remember(attachment.id) { mutableStateOf(false) }

    var activeTool by remember { mutableStateOf(AnnotatorTool.FREEHAND) }
    var activeColor by remember { mutableStateOf(ANNOTATOR_PALETTE.first()) }
    var strokeScale by remember { mutableFloatStateOf(1f) } // 0.7f, 1f, 1.5f
    val strokes = remember(attachment.id) { mutableStateListOf<AnnotationStroke>() }
    var inProgressStroke by remember { mutableStateOf<AnnotationStroke?>(null) }
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }

    LaunchedEffect(attachment.id) {
        loading = true
        loadError = null
        try {
            val bytes = loadBytes()
            val bmp = withContext(Dispatchers.Default) {
                decodeBoundedBitmap(bytes, maxDimension = 2048)
            } ?: error("Could not decode image")
            sourceBitmap = bmp
            loading = false
        } catch (e: Exception) {
            loadError = e.message ?: "Failed to load image"
            loading = false
        }
    }

    Dialog(
        onDismissRequest = { if (!saving) onDismiss() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            // Top bar: Close, Title, Undo, Clear, Save
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(colors.surface)
                        .border(0.5.dp, colors.hairline, CircleShape)
                        .pcHoverHighlight(enabled = !saving)
                        .clickable(enabled = !saving, onClick = onDismiss),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Close editor",
                        tint = colors.text,
                        modifier = Modifier.size(19.dp),
                    )
                }

                Text(
                    text = "Annotate",
                    color = colors.text,
                    style = type.collapsedTitle,
                )

                Spacer(Modifier.weight(1f))

                val hasStrokes = strokes.isNotEmpty()
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(38.dp)
                        .alpha(if (hasStrokes && !saving) 1f else 0.35f)
                        .clip(CircleShape)
                        .background(colors.surface)
                        .border(0.5.dp, colors.hairline, CircleShape)
                        .pcHoverHighlight(enabled = hasStrokes && !saving)
                        .clickable(enabled = hasStrokes && !saving) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            if (strokes.isNotEmpty()) {
                                strokes.removeAt(strokes.lastIndex)
                            }
                        },
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Undo,
                        contentDescription = "Undo stroke",
                        tint = colors.text,
                        modifier = Modifier.size(18.dp),
                    )
                }

                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(38.dp)
                        .alpha(if (hasStrokes && !saving) 1f else 0.35f)
                        .clip(CircleShape)
                        .background(colors.surface)
                        .border(0.5.dp, colors.hairline, CircleShape)
                        .pcHoverHighlight(enabled = hasStrokes && !saving)
                        .clickable(enabled = hasStrokes && !saving) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            strokes.clear()
                        },
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteSweep,
                        contentDescription = "Clear all annotations",
                        tint = colors.text,
                        modifier = Modifier.size(18.dp),
                    )
                }

                val canSave = sourceBitmap != null && !saving && !loading
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    modifier = Modifier
                        .height(38.dp)
                        .alpha(if (canSave) 1f else 0.45f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (canSave) colors.accent else colors.surfaceRaised)
                        .pcHoverHighlight(enabled = canSave)
                        .clickable(enabled = canSave) {
                            val bmp = sourceBitmap ?: return@clickable
                            saving = true
                            val snapshotStrokes = strokes.toList()
                            scope.launch {
                                try {
                                    val bytes = withContext(Dispatchers.Default) {
                                        renderAnnotatedBytes(bmp, snapshotStrokes)
                                    }
                                    val baseName = attachment.name.substringBeforeLast('.', attachment.name)
                                        .ifBlank { "annotated" }
                                    val outName = if (baseName.endsWith("_annotated")) {
                                        "$baseName.png"
                                    } else {
                                        "${baseName}_annotated.png"
                                    }
                                    onSaveAnnotated(
                                        PickedLocalFile(
                                            name = outName,
                                            mimeType = "image/png",
                                            bytes = bytes,
                                        ),
                                    )
                                } finally {
                                    saving = false
                                }
                            }
                        }
                        .padding(horizontal = 14.dp),
                ) {
                    if (saving) {
                        CircularProgressIndicator(
                            color = colors.onAccent,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(15.dp),
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = null,
                            tint = colors.onAccent,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Text(
                        text = "Save",
                        color = colors.onAccent,
                        style = type.chip.copy(fontWeight = FontWeight.SemiBold),
                    )
                }
            }

            // Interactive Canvas workspace
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            ) {
                when {
                    loading -> {
                        CircularProgressIndicator(
                            color = colors.accent,
                            strokeWidth = 2.5.dp,
                            modifier = Modifier.size(28.dp),
                        )
                    }

                    loadError != null -> {
                        Text(
                            text = loadError.orEmpty(),
                            color = colors.bad,
                            style = type.body,
                        )
                    }

                    sourceBitmap != null -> {
                        val bmp = sourceBitmap!!
                        val imageBitmap = remember(bmp) { bmp.asImageBitmap() }
                        val bounds = remember(canvasSize, bmp.width, bmp.height) {
                            computeFitBounds(canvasSize, bmp.width, bmp.height)
                        }

                        Canvas(
                            modifier = Modifier
                                .fillMaxSize()
                                .onSizeChanged { canvasSize = it }
                                .pointerInput(activeTool, activeColor, strokeScale, bounds) {
                                    detectDragGestures(
                                        onDragStart = { startOffset ->
                                            if (bounds.width <= 0f || bounds.height <= 0f) return@detectDragGestures
                                            val normStart = bounds.toNormalized(startOffset)
                                            val baseWidth = when (activeTool) {
                                                AnnotatorTool.HIGHLIGHT -> 0.036f
                                                else -> 0.0085f
                                            } * strokeScale
                                            inProgressStroke = AnnotationStroke(
                                                tool = activeTool,
                                                color = activeColor,
                                                widthFraction = baseWidth,
                                                points = listOf(normStart),
                                            )
                                        },
                                        onDrag = { change, _ ->
                                            change.consume()
                                            val cur = inProgressStroke ?: return@detectDragGestures
                                            val normPt = bounds.toNormalized(change.position)
                                            val nextPoints = when (cur.tool) {
                                                AnnotatorTool.ARROW,
                                                AnnotatorTool.CIRCLE,
                                                -> listOf(cur.points.first(), normPt)

                                                AnnotatorTool.FREEHAND,
                                                AnnotatorTool.HIGHLIGHT,
                                                -> cur.points + normPt
                                            }
                                            inProgressStroke = cur.copy(points = nextPoints)
                                        },
                                        onDragEnd = {
                                            inProgressStroke?.let { finished ->
                                                if (finished.points.isNotEmpty()) {
                                                    strokes.add(finished)
                                                }
                                            }
                                            inProgressStroke = null
                                        },
                                        onDragCancel = {
                                            inProgressStroke = null
                                        },
                                    )
                                },
                        ) {
                            if (bounds.width > 0f && bounds.height > 0f) {
                                drawImage(
                                    image = imageBitmap,
                                    dstOffset = IntOffset(bounds.left.roundToInt(), bounds.top.roundToInt()),
                                    dstSize = IntSize(bounds.width.roundToInt(), bounds.height.roundToInt()),
                                )
                                for (s in strokes) {
                                    drawAnnotationStroke(s, bounds)
                                }
                                inProgressStroke?.let { drawAnnotationStroke(it, bounds) }
                            }
                        }
                    }
                }
            }

            // Bottom tool & color bar
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.surface)
                    .border(0.5.dp, colors.hairline)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
            ) {
                // Tool selector
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    for (tool in AnnotatorTool.entries) {
                        val selected = activeTool == tool
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center,
                            modifier = Modifier
                                .weight(1f)
                                .height(36.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (selected) colors.accentSoft else colors.surfaceRaised)
                                .border(
                                    width = if (selected) 1.dp else 0.5.dp,
                                    color = if (selected) colors.accent else colors.hairline,
                                    shape = RoundedCornerShape(10.dp),
                                )
                                .pcHoverHighlight()
                                .clickable {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    activeTool = tool
                                }
                                .padding(horizontal = 6.dp),
                        ) {
                            Icon(
                                imageVector = tool.icon,
                                contentDescription = tool.label,
                                tint = if (selected) colors.accent else colors.textDim,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = tool.label,
                                color = if (selected) colors.accent else colors.text,
                                style = type.micro.copy(fontWeight = FontWeight.Medium),
                                modifier = Modifier.padding(start = 4.dp),
                            )
                        }
                    }
                }

                // Color swatches + stroke size toggle
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        for (swatch in ANNOTATOR_PALETTE) {
                            val selected = activeColor == swatch
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .border(
                                        width = if (selected) 2.dp else 0.75.dp,
                                        color = if (selected) colors.text else colors.hairline,
                                        shape = CircleShape,
                                    )
                                    .clickable {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        activeColor = swatch
                                    },
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(24.dp)
                                        .clip(CircleShape)
                                        .background(swatch),
                                )
                            }
                        }
                    }

                    // Stroke thickness selector
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val sizes = listOf(0.7f to 5.dp, 1.0f to 8.dp, 1.5f to 11.dp)
                        for ((scaleVal, dotSize) in sizes) {
                            val selected = strokeScale == scaleVal
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(CircleShape)
                                    .background(if (selected) colors.surfaceRaised else Color.Transparent)
                                    .border(
                                        width = if (selected) 1.dp else 0.5.dp,
                                        color = if (selected) colors.accent else colors.hairline,
                                        shape = CircleShape,
                                    )
                                    .clickable { strokeScale = scaleVal },
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(dotSize)
                                        .clip(CircleShape)
                                        .background(if (selected) activeColor else colors.textDim),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun DrawScope.drawAnnotationStroke(
    stroke: AnnotationStroke,
    bounds: ImageDrawBounds,
) {
    if (stroke.points.isEmpty()) return
    val minSide = min(bounds.width, bounds.height)
    val strokePx = (stroke.widthFraction * minSide).coerceAtLeast(3f)
    val drawColor = if (stroke.tool == AnnotatorTool.HIGHLIGHT) {
        stroke.color.copy(alpha = 0.36f)
    } else {
        stroke.color
    }
    val style = Stroke(
        width = strokePx,
        cap = StrokeCap.Round,
        join = StrokeJoin.Round,
    )

    when (stroke.tool) {
        AnnotatorTool.FREEHAND,
        AnnotatorTool.HIGHLIGHT,
        -> {
            if (stroke.points.size == 1) {
                drawCircle(
                    color = drawColor,
                    radius = strokePx / 2f,
                    center = bounds.toCanvas(stroke.points.first()),
                )
            } else {
                val path = Path().apply {
                    val first = bounds.toCanvas(stroke.points.first())
                    moveTo(first.x, first.y)
                    for (i in 1 until stroke.points.size) {
                        val pt = bounds.toCanvas(stroke.points[i])
                        lineTo(pt.x, pt.y)
                    }
                }
                drawPath(path = path, color = drawColor, style = style)
            }
        }

        AnnotatorTool.CIRCLE -> {
            if (stroke.points.size >= 2) {
                val p1 = bounds.toCanvas(stroke.points.first())
                val p2 = bounds.toCanvas(stroke.points.last())
                val left = min(p1.x, p2.x)
                val top = min(p1.y, p2.y)
                val w = max(2f, kotlin.math.abs(p2.x - p1.x))
                val h = max(2f, kotlin.math.abs(p2.y - p1.y))
                drawOval(
                    color = drawColor,
                    topLeft = Offset(left, top),
                    size = Size(w, h),
                    style = style,
                )
            }
        }

        AnnotatorTool.ARROW -> {
            if (stroke.points.size >= 2) {
                val start = bounds.toCanvas(stroke.points.first())
                val end = bounds.toCanvas(stroke.points.last())
                drawLine(
                    color = drawColor,
                    start = start,
                    end = end,
                    strokeWidth = strokePx,
                    cap = StrokeCap.Round,
                )
                val angle = atan2((end.y - start.y).toDouble(), (end.x - start.x).toDouble())
                val headLen = max(strokePx * 3.2f, minSide * 0.032f)
                val spread = Math.toRadians(28.0)
                val wing1 = Offset(
                    x = end.x - (headLen * cos(angle - spread)).toFloat(),
                    y = end.y - (headLen * sin(angle - spread)).toFloat(),
                )
                val wing2 = Offset(
                    x = end.x - (headLen * cos(angle + spread)).toFloat(),
                    y = end.y - (headLen * sin(angle + spread)).toFloat(),
                )
                drawLine(color = drawColor, start = end, end = wing1, strokeWidth = strokePx, cap = StrokeCap.Round)
                drawLine(color = drawColor, start = end, end = wing2, strokeWidth = strokePx, cap = StrokeCap.Round)
            }
        }
    }
}

private fun decodeBoundedBitmap(bytes: ByteArray, maxDimension: Int): Bitmap? {
    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    val rawW = opts.outWidth
    val rawH = opts.outHeight
    if (rawW <= 0 || rawH <= 0) return null

    var sample = 1
    while ((rawW / sample) > maxDimension || (rawH / sample) > maxDimension) {
        sample *= 2
    }
    val decodeOpts = BitmapFactory.Options().apply {
        inSampleSize = sample
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
}

private fun renderAnnotatedBytes(
    source: Bitmap,
    strokes: List<AnnotationStroke>,
): ByteArray {
    val outBitmap = source.copy(Bitmap.Config.ARGB_8888, true)
    val canvas = AndroidCanvas(outBitmap)
    val w = outBitmap.width.toFloat()
    val h = outBitmap.height.toFloat()
    val minSide = min(w, h)

    val paint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
        style = AndroidPaint.Style.STROKE
        strokeCap = AndroidPaint.Cap.ROUND
        strokeJoin = AndroidPaint.Join.ROUND
    }

    for (stroke in strokes) {
        if (stroke.points.isEmpty()) continue
        val strokePx = (stroke.widthFraction * minSide).coerceAtLeast(4f)
        paint.strokeWidth = strokePx
        paint.color = if (stroke.tool == AnnotatorTool.HIGHLIGHT) {
            stroke.color.copy(alpha = 0.36f).toArgb()
        } else {
            stroke.color.toArgb()
        }

        when (stroke.tool) {
            AnnotatorTool.FREEHAND,
            AnnotatorTool.HIGHLIGHT,
            -> {
                if (stroke.points.size == 1) {
                    val p = stroke.points.first()
                    paint.style = AndroidPaint.Style.FILL
                    canvas.drawCircle(p.x * w, p.y * h, strokePx / 2f, paint)
                    paint.style = AndroidPaint.Style.STROKE
                } else {
                    val path = AndroidPath()
                    val first = stroke.points.first()
                    path.moveTo(first.x * w, first.y * h)
                    for (i in 1 until stroke.points.size) {
                        val pt = stroke.points[i]
                        path.lineTo(pt.x * w, pt.y * h)
                    }
                    canvas.drawPath(path, paint)
                }
            }

            AnnotatorTool.CIRCLE -> {
                if (stroke.points.size >= 2) {
                    val p1 = stroke.points.first()
                    val p2 = stroke.points.last()
                    val rect = RectF(
                        min(p1.x, p2.x) * w,
                        min(p1.y, p2.y) * h,
                        max(p1.x, p2.x) * w,
                        max(p1.y, p2.y) * h,
                    )
                    canvas.drawOval(rect, paint)
                }
            }

            AnnotatorTool.ARROW -> {
                if (stroke.points.size >= 2) {
                    val s = stroke.points.first()
                    val e = stroke.points.last()
                    val sx = s.x * w
                    val sy = s.y * h
                    val ex = e.x * w
                    val ey = e.y * h
                    canvas.drawLine(sx, sy, ex, ey, paint)
                    val angle = atan2((ey - sy).toDouble(), (ex - sx).toDouble())
                    val headLen = max(strokePx * 3.2f, minSide * 0.032f)
                    val spread = Math.toRadians(28.0)
                    canvas.drawLine(
                        ex,
                        ey,
                        ex - (headLen * cos(angle - spread)).toFloat(),
                        ey - (headLen * sin(angle - spread)).toFloat(),
                        paint,
                    )
                    canvas.drawLine(
                        ex,
                        ey,
                        ex - (headLen * cos(angle + spread)).toFloat(),
                        ey - (headLen * sin(angle + spread)).toFloat(),
                        paint,
                    )
                }
            }
        }
    }

    val baos = ByteArrayOutputStream()
    outBitmap.compress(Bitmap.CompressFormat.PNG, 95, baos)
    outBitmap.recycle()
    return baos.toByteArray()
}
