package com.neekhar.pccontrol.feature.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ControlCamera
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.PcStatusDot
import com.neekhar.pccontrol.core.ui.pcHoverHighlight
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Full-screen interactive Compose overlay for controlling a live `helium-pilot` browser tab
 * during a CAPTCHA / 2FA / login handoff.
 *
 * Features:
 * - Off-main-thread JPEG frame SSE streaming (`streamFlow`)
 * - Pixel-accurate coordinate transform accounting for letterboxing, zoom, and pan
 * - Unified gesture detector: single tap -> `click`, 2-finger pinch-zoom & pan, 1-finger pan/wheel
 *   or toggleable Drag mode (`mousedown` -> throttled `mousemove` -> `mouseup`) for slider CAPTCHAs
 * - One-tap "Zoom CAPTCHA" button when `captchaRect != null`
 * - Private toggleable keyboard bar (password-masked by default, zero IME learning/autocorrect)
 * - Restrained dark native UI (`#000000` bg, `#141414` bars, `#3DDC97` mint Done CTA)
 */
@Composable
fun BrowserHandoffSheet(
    session: BrowserHandoffSession,
    streamFlow: Flow<HandoffStreamEvent>,
    initialFrame: ImageBitmap? = null,
    submittingComplete: Boolean = false,
    onSendInput: (List<BrowserHandoffInputEvent>) -> Unit,
    onComplete: (status: String) -> Unit,
    onMinimize: () -> Unit,
    onFrameCaptured: ((ImageBitmap) -> Unit)? = null,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val scope = rememberCoroutineScope()

    var liveSession by remember(session.id) { mutableStateOf(session) }
    LaunchedEffect(session) {
        if (session.id == liveSession.id) {
            liveSession = session
        }
    }

    var currentFrame by remember(session.id) { mutableStateOf(initialFrame) }
    var streamConnected by remember(session.id) { mutableStateOf(false) }
    var streamError by remember(session.id) { mutableStateOf<String?>(null) }
    var frameViewportWidth by remember(session.id) { mutableStateOf(session.safeViewportWidth) }
    var frameViewportHeight by remember(session.id) { mutableStateOf(session.safeViewportHeight) }
    var endedNotice by remember(session.id) { mutableStateOf<String?>(null) }

    val scale = remember(session.id) { Animatable(BrowserHandoffGeometry.MIN_ZOOM) }
    val offsetX = remember(session.id) { Animatable(0f) }
    val offsetY = remember(session.id) { Animatable(0f) }
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }

    var dragMode by remember(session.id) { mutableStateOf(false) }
    var keyboardOpen by remember(session.id) { mutableStateOf(false) }
    var maskInput by remember(session.id) { mutableStateOf(true) }
    var privateText by remember(session.id) { mutableStateOf("") }
    val keyboardFocusRequester = remember { FocusRequester() }

    // Brief visual tap feedback ring in canvas coordinates
    var tapRingCenter by remember { mutableStateOf<Offset?>(null) }
    var tapRingNonce by remember { mutableLongStateOf(0L) }
    val tapRingProgress = remember { Animatable(0f) }

    LaunchedEffect(tapRingNonce) {
        if (tapRingCenter == null) return@LaunchedEffect
        tapRingProgress.snapTo(0f)
        tapRingProgress.animateTo(1f, animationSpec = spring(stiffness = Spring.StiffnessMedium))
        tapRingCenter = null
    }

    // Clear sensitive keyboard text when leaving composition.
    DisposableEffect(session.id) {
        onDispose {
            privateText = ""
        }
    }

    LaunchedEffect(keyboardOpen) {
        if (keyboardOpen) {
            runCatching { keyboardFocusRequester.requestFocus() }
        }
    }

    // Tabular countdown ticker
    var nowMs by remember(session.id) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(liveSession.id, liveSession.expiresAt) {
        if (liveSession.expiresAt <= 0L) return@LaunchedEffect
        while (true) {
            nowMs = System.currentTimeMillis()
            if (nowMs >= liveSession.expiresAt) break
            delay(1_000L)
        }
    }

    val latestOnFrameCaptured by rememberUpdatedState(onFrameCaptured)
    val latestOnMinimize by rememberUpdatedState(onMinimize)

    // Live SSE frame & state stream collector
    LaunchedEffect(session.id, streamFlow) {
        streamFlow.collect { ev ->
            when (ev) {
                is HandoffStreamEvent.ConnectionChanged -> {
                    streamConnected = ev.connected
                    streamError = if (ev.connected) null else ev.error
                }
                is HandoffStreamEvent.State -> {
                    liveSession = ev.session
                    frameViewportWidth = ev.session.safeViewportWidth
                    frameViewportHeight = ev.session.safeViewportHeight
                    if (!ev.session.isActive) {
                        endedNotice = "Handoff ${ev.session.status}"
                    }
                }
                is HandoffStreamEvent.Frame -> {
                    currentFrame = ev.bitmap
                    streamConnected = true
                    streamError = null
                    if (ev.deviceWidth in 100..8192 && ev.deviceHeight in 100..8192) {
                        frameViewportWidth = ev.deviceWidth
                        frameViewportHeight = ev.deviceHeight
                    }
                    latestOnFrameCaptured?.invoke(ev.bitmap)
                }
                is HandoffStreamEvent.Closed -> {
                    if (endedNotice == null) {
                        endedNotice = "Handoff ended"
                    }
                    delay(450L)
                    latestOnMinimize()
                }
            }
        }
    }

    val latestDragMode by rememberUpdatedState(dragMode)
    val latestVpW by rememberUpdatedState(frameViewportWidth)
    val latestVpH by rememberUpdatedState(frameViewportHeight)
    val latestOnSendInput by rememberUpdatedState(onSendInput)

    fun animateZoomTo(targetScale: Float, targetOffsetX: Float, targetOffsetY: Float) {
        scope.launch {
            val spec = spring<Float>(stiffness = Spring.StiffnessMediumLow)
            launch { scale.animateTo(targetScale, spec) }
            launch { offsetX.animateTo(targetOffsetX, spec) }
            launch { offsetY.animateTo(targetOffsetY, spec) }
        }
    }

    fun resetZoom() {
        animateZoomTo(BrowserHandoffGeometry.MIN_ZOOM, 0f, 0f)
    }

    fun zoomToCaptcha() {
        val rect = liveSession.captchaRect ?: return
        if (!rect.isValid || canvasSize.width <= 0 || canvasSize.height <= 0) return
        val (s, ox, oy) = BrowserHandoffGeometry.computeCaptchaZoomTarget(
            rect = rect,
            canvasWidthPx = canvasSize.width.toFloat(),
            canvasHeightPx = canvasSize.height.toFloat(),
            viewportWidth = frameViewportWidth,
            viewportHeight = frameViewportHeight,
        )
        animateZoomTo(s, ox, oy)
    }

    fun flushPrivateText() {
        val snapshot = privateText
        if (snapshot.isEmpty()) return
        privateText = ""
        latestOnSendInput(listOf(BrowserHandoffInputEvent(type = "text", text = snapshot)))
    }

    val remainingSec = BrowserHandoffGeometry.remainingSeconds(liveSession.expiresAt, nowMs)
    val countdownText = remainingSec?.let { BrowserHandoffGeometry.formatCountdown(it) }
    val countdownColor = when {
        remainingSec == null -> colors.textFaint
        remainingSec <= 15 -> colors.bad
        remainingSec <= 60 -> colors.warn
        else -> colors.textDim
    }
    val statusDotColor = when {
        endedNotice != null -> colors.warn
        streamConnected -> colors.ok
        else -> colors.warn
    }
    val statusLabel = when {
        endedNotice != null -> endedNotice.orEmpty()
        streamConnected -> "Live"
        else -> "Connecting…"
    }

    Dialog(
        onDismissRequest = onMinimize,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.bg)
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding(),
        ) {
            // Top bar: Back, Reload, Domain + Countdown, Reset 1x (when zoomed), Minimize
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.surface)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
            ) {
                HandoffIconChip(
                    icon = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "Back",
                    enabled = !submittingComplete,
                    onClick = { latestOnSendInput(listOf(BrowserHandoffInputEvent(type = "back"))) },
                )
                HandoffIconChip(
                    icon = Icons.Rounded.Refresh,
                    contentDescription = "Reload",
                    enabled = !submittingComplete,
                    onClick = { latestOnSendInput(listOf(BrowserHandoffInputEvent(type = "reload"))) },
                )

                Column(
                    verticalArrangement = Arrangement.spacedBy(1.dp),
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 4.dp),
                ) {
                    Text(
                        text = liveSession.displayDomain,
                        color = colors.text,
                        style = type.cardTitle.copy(fontWeight = FontWeight.SemiBold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        PcStatusDot(color = statusDotColor, size = 7.dp)
                        Text(
                            text = statusLabel,
                            color = colors.textDim,
                            style = type.micro,
                            maxLines = 1,
                        )
                        if (countdownText != null) {
                            Text(text = "·", color = colors.textFaint, style = type.micro)
                            Text(
                                text = countdownText,
                                color = countdownColor,
                                style = type.micro.tabular(),
                                maxLines = 1,
                            )
                        }
                    }
                }

                if (scale.value > 1.05f) {
                    HandoffIconChip(
                        icon = Icons.Rounded.FullscreenExit,
                        contentDescription = "Reset zoom",
                        onClick = ::resetZoom,
                    )
                }

                HandoffIconChip(
                    icon = Icons.Rounded.Close,
                    contentDescription = "Minimize",
                    onClick = onMinimize,
                )
            }

            if (liveSession.reason.isNotBlank()) {
                HorizontalDivider(thickness = 0.5.dp, color = colors.hairline)
                Text(
                    text = liveSession.reason,
                    color = colors.textDim,
                    style = type.caption,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.surface)
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                )
            }

            HorizontalDivider(thickness = 0.5.dp, color = colors.hairline)

            // Interactive live browser viewport stage
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(colors.bg)
                    .clipToBounds()
                    .onSizeChanged { canvasSize = it }
                    .pointerInput(session.id, canvasSize) {
                        if (canvasSize.width <= 0 || canvasSize.height <= 0) return@pointerInput
                        val cw = canvasSize.width.toFloat()
                        val ch = canvasSize.height.toFloat()
                        val touchSlop = viewConfiguration.touchSlop

                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val downPos = down.position
                            var lastPos = downPos
                            var moved = false
                            var multiTouch = false
                            var dragStarted = false
                            var lastDragMoveSentMs = 0L
                            var lastWheelSentMs = 0L
                            var scrollAccumX = 0f
                            var scrollAccumY = 0f

                            while (true) {
                                val event = awaitPointerEvent()
                                val pressed = event.changes.filter { it.pressed }
                                if (pressed.isEmpty()) {
                                    event.changes.lastOrNull()?.let { lastPos = it.position }
                                    break
                                }

                                if (pressed.size >= 2) {
                                    if (!multiTouch) {
                                        multiTouch = true
                                        if (dragStarted) {
                                            val (ux, uy) = BrowserHandoffGeometry.screenToViewport(
                                                touchX = lastPos.x,
                                                touchY = lastPos.y,
                                                canvasWidthPx = cw,
                                                canvasHeightPx = ch,
                                                viewportWidth = latestVpW,
                                                viewportHeight = latestVpH,
                                                scale = scale.value,
                                                offsetX = offsetX.value,
                                                offsetY = offsetY.value,
                                            )
                                            latestOnSendInput(
                                                listOf(BrowserHandoffInputEvent(type = "mouseup", x = ux, y = uy)),
                                            )
                                            dragStarted = false
                                        }
                                    }
                                    val rawZoom = event.calculateZoom()
                                    val zoomChange = if (rawZoom.isFinite() && rawZoom > 0f) rawZoom else 1f
                                    val panChange = event.calculatePan()
                                    val centroid = event.calculateCentroid(useCurrent = false)

                                    val oldScale = scale.value
                                    val newScale = (oldScale * zoomChange).coerceIn(
                                        BrowserHandoffGeometry.MIN_ZOOM,
                                        BrowserHandoffGeometry.MAX_ZOOM,
                                    )
                                    val scaleFactor = if (oldScale > 0f) newScale / oldScale else 1f
                                    val cx = if (centroid != Offset.Unspecified) centroid.x - cw / 2f else 0f
                                    val cy = if (centroid != Offset.Unspecified) centroid.y - ch / 2f else 0f
                                    val safePanX = if (panChange.x.isFinite()) panChange.x else 0f
                                    val safePanY = if (panChange.y.isFinite()) panChange.y else 0f
                                    val rawOffX = cx - (cx - offsetX.value) * scaleFactor + safePanX
                                    val rawOffY = cy - (cy - offsetY.value) * scaleFactor + safePanY
                                    val (clampedX, clampedY) = BrowserHandoffGeometry.clampPanOffset(
                                        scale = newScale,
                                        offsetX = rawOffX,
                                        offsetY = rawOffY,
                                        canvasWidthPx = cw,
                                        canvasHeightPx = ch,
                                        viewportWidth = latestVpW,
                                        viewportHeight = latestVpH,
                                    )
                                    scope.launch {
                                        scale.snapTo(newScale)
                                        offsetX.snapTo(clampedX)
                                        offsetY.snapTo(clampedY)
                                    }
                                    event.changes.forEach { it.consume() }
                                } else if (!multiTouch) {
                                    val change = pressed.first()
                                    val delta = change.positionChange()
                                    lastPos = change.position
                                    if (!moved && (change.position - downPos).getDistance() > touchSlop) {
                                        moved = true
                                    }
                                    if (moved) {
                                        val now = System.currentTimeMillis()
                                        if (latestDragMode) {
                                            if (!dragStarted) {
                                                val (sx, sy) = BrowserHandoffGeometry.screenToViewport(
                                                    touchX = downPos.x,
                                                    touchY = downPos.y,
                                                    canvasWidthPx = cw,
                                                    canvasHeightPx = ch,
                                                    viewportWidth = latestVpW,
                                                    viewportHeight = latestVpH,
                                                    scale = scale.value,
                                                    offsetX = offsetX.value,
                                                    offsetY = offsetY.value,
                                                )
                                                latestOnSendInput(
                                                    listOf(BrowserHandoffInputEvent(type = "mousedown", x = sx, y = sy)),
                                                )
                                                dragStarted = true
                                                lastDragMoveSentMs = now
                                            }
                                            if (now - lastDragMoveSentMs >= DRAG_MOVE_THROTTLE_MS) {
                                                val (mx, my) = BrowserHandoffGeometry.screenToViewport(
                                                    touchX = change.position.x,
                                                    touchY = change.position.y,
                                                    canvasWidthPx = cw,
                                                    canvasHeightPx = ch,
                                                    viewportWidth = latestVpW,
                                                    viewportHeight = latestVpH,
                                                    scale = scale.value,
                                                    offsetX = offsetX.value,
                                                    offsetY = offsetY.value,
                                                )
                                                latestOnSendInput(
                                                    listOf(BrowserHandoffInputEvent(type = "mousemove", x = mx, y = my)),
                                                )
                                                lastDragMoveSentMs = now
                                            }
                                            change.consume()
                                        } else if (scale.value > 1.02f) {
                                            val (clampedX, clampedY) = BrowserHandoffGeometry.clampPanOffset(
                                                scale = scale.value,
                                                offsetX = offsetX.value + delta.x,
                                                offsetY = offsetY.value + delta.y,
                                                canvasWidthPx = cw,
                                                canvasHeightPx = ch,
                                                viewportWidth = latestVpW,
                                                viewportHeight = latestVpH,
                                            )
                                            scope.launch {
                                                offsetX.snapTo(clampedX)
                                                offsetY.snapTo(clampedY)
                                            }
                                            change.consume()
                                        } else {
                                            // At 1x zoom in Scroll mode: translate vertical/horizontal swipes into browser wheel events
                                            scrollAccumX -= delta.x
                                            scrollAccumY -= delta.y
                                            if (now - lastWheelSentMs >= WHEEL_THROTTLE_MS &&
                                                (abs(scrollAccumX) >= 10f || abs(scrollAccumY) >= 10f)
                                            ) {
                                                val (wx, wy) = BrowserHandoffGeometry.screenToViewport(
                                                    touchX = downPos.x,
                                                    touchY = downPos.y,
                                                    canvasWidthPx = cw,
                                                    canvasHeightPx = ch,
                                                    viewportWidth = latestVpW,
                                                    viewportHeight = latestVpH,
                                                    scale = scale.value,
                                                    offsetX = offsetX.value,
                                                    offsetY = offsetY.value,
                                                )
                                                latestOnSendInput(
                                                    listOf(
                                                        BrowserHandoffInputEvent(
                                                            type = "wheel",
                                                            x = wx,
                                                            y = wy,
                                                            deltaX = scrollAccumX.roundToInt(),
                                                            deltaY = scrollAccumY.roundToInt(),
                                                        ),
                                                    ),
                                                )
                                                scrollAccumX = 0f
                                                scrollAccumY = 0f
                                                lastWheelSentMs = now
                                            }
                                            change.consume()
                                        }
                                    }
                                }
                            }

                            if (dragStarted) {
                                val (ux, uy) = BrowserHandoffGeometry.screenToViewport(
                                    touchX = lastPos.x,
                                    touchY = lastPos.y,
                                    canvasWidthPx = cw,
                                    canvasHeightPx = ch,
                                    viewportWidth = latestVpW,
                                    viewportHeight = latestVpH,
                                    scale = scale.value,
                                    offsetX = offsetX.value,
                                    offsetY = offsetY.value,
                                )
                                latestOnSendInput(
                                    listOf(BrowserHandoffInputEvent(type = "mouseup", x = ux, y = uy)),
                                )
                            } else if (!moved && !multiTouch) {
                                val (cx, cy) = BrowserHandoffGeometry.screenToViewport(
                                    touchX = downPos.x,
                                    touchY = downPos.y,
                                    canvasWidthPx = cw,
                                    canvasHeightPx = ch,
                                    viewportWidth = latestVpW,
                                    viewportHeight = latestVpH,
                                    scale = scale.value,
                                    offsetX = offsetX.value,
                                    offsetY = offsetY.value,
                                )
                                tapRingCenter = downPos
                                tapRingNonce += 1L
                                latestOnSendInput(
                                    listOf(BrowserHandoffInputEvent(type = "click", x = cx, y = cy)),
                                )
                            }
                        }
                    },
            ) {
                val frame = currentFrame
                if (frame != null) {
                    Image(
                        bitmap = frame,
                        contentDescription = "Live browser tab",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                scaleX = scale.value
                                scaleY = scale.value
                                translationX = offsetX.value
                                translationY = offsetY.value
                            },
                    )
                } else {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.padding(24.dp),
                    ) {
                        CircularProgressIndicator(
                            color = colors.accent,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(24.dp),
                        )
                        Text(
                            text = if (streamError != null) "Reconnecting to browser…" else "Waiting for live view…",
                            color = colors.textDim,
                            style = type.caption,
                        )
                    }
                }

                // Subtle mint tap-feedback ring
                val ringCenter = tapRingCenter
                if (ringCenter != null) {
                    val p = tapRingProgress.value.coerceIn(0f, 1f)
                    val accentColor = colors.accent
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val radius = (10.dp.toPx() + 14.dp.toPx() * p)
                        drawCircle(
                            color = accentColor.copy(alpha = (1f - p) * 0.85f),
                            radius = radius,
                            center = ringCenter,
                            style = Stroke(width = 2.dp.toPx()),
                        )
                    }
                }
            }

            // Toggleable Private Keyboard Bar (masked by default; zero IME learning/autocorrect)
            AnimatedVisibility(
                visible = keyboardOpen,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                Column(modifier = Modifier.fillMaxWidth().background(colors.surface)) {
                    HorizontalDivider(thickness = 0.5.dp, color = colors.hairline)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        HandoffIconChip(
                            icon = if (maskInput) Icons.Rounded.Visibility else Icons.Rounded.VisibilityOff,
                            contentDescription = if (maskInput) "Show input" else "Mask input",
                            onClick = { maskInput = !maskInput },
                        )

                        Box(
                            contentAlignment = Alignment.CenterStart,
                            modifier = Modifier
                                .weight(1f)
                                .height(40.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(colors.bg)
                                .border(0.5.dp, colors.hairline, RoundedCornerShape(12.dp))
                                .padding(horizontal = 12.dp),
                        ) {
                            if (privateText.isEmpty()) {
                                Text(
                                    text = if (maskInput) "Private input (password / OTP)…" else "Type text to send…",
                                    color = colors.textFaint,
                                    style = type.body,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            BasicTextField(
                                value = privateText,
                                onValueChange = { privateText = it },
                                singleLine = true,
                                textStyle = type.body.copy(color = colors.text),
                                cursorBrush = SolidColor(colors.accent),
                                visualTransformation = if (maskInput) {
                                    PasswordVisualTransformation()
                                } else {
                                    VisualTransformation.None
                                },
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = if (maskInput) KeyboardType.Password else KeyboardType.Text,
                                    autoCorrectEnabled = false,
                                    imeAction = ImeAction.Send,
                                ),
                                keyboardActions = KeyboardActions(
                                    onSend = {
                                        flushPrivateText()
                                        latestOnSendInput(
                                            listOf(BrowserHandoffInputEvent(type = "key", key = "Enter")),
                                        )
                                    },
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(keyboardFocusRequester),
                            )
                        }

                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .height(38.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(colors.surfaceRaised)
                                .pcHoverHighlight()
                                .clickable {
                                    latestOnSendInput(
                                        listOf(BrowserHandoffInputEvent(type = "key", key = "Backspace")),
                                    )
                                }
                                .padding(horizontal = 10.dp),
                        ) {
                            Text(text = "⌫", color = colors.text, style = type.chip)
                        }

                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .height(38.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(colors.surfaceRaised)
                                .pcHoverHighlight()
                                .clickable {
                                    if (privateText.isNotEmpty()) {
                                        flushPrivateText()
                                    }
                                    latestOnSendInput(
                                        listOf(BrowserHandoffInputEvent(type = "key", key = "Enter")),
                                    )
                                }
                                .padding(horizontal = 10.dp),
                        ) {
                            Text(text = "↵", color = colors.text, style = type.chip)
                        }

                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(38.dp)
                                .alpha(if (privateText.isNotEmpty()) 1f else 0.45f)
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (privateText.isNotEmpty()) colors.accent else colors.surfaceRaised)
                                .clickable(enabled = privateText.isNotEmpty()) { flushPrivateText() },
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.Send,
                                contentDescription = "Send text",
                                tint = if (privateText.isNotEmpty()) colors.onAccent else colors.textDim,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }

            HorizontalDivider(thickness = 0.5.dp, color = colors.hairline)

            // Bottom action bar: scrollable tool toggles on left; Cancel & mint Done pinned on right
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.surface)
                    .padding(horizontal = 10.dp, vertical = 9.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                ) {
                    HandoffToggleChip(
                        icon = Icons.Rounded.Keyboard,
                        label = "Keys",
                        active = keyboardOpen,
                        onClick = { keyboardOpen = !keyboardOpen },
                    )

                    HandoffToggleChip(
                        icon = if (dragMode) Icons.Rounded.TouchApp else Icons.Rounded.ControlCamera,
                        label = if (dragMode) "Drag" else "Scroll",
                        active = dragMode,
                        onClick = { dragMode = !dragMode },
                    )

                    val hasCaptchaRect = liveSession.captchaRect?.isValid == true
                    if (hasCaptchaRect) {
                        HandoffToggleChip(
                            icon = Icons.Rounded.Search,
                            label = "CAPTCHA",
                            active = false,
                            onClick = ::zoomToCaptcha,
                        )
                    }
                }

                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .height(38.dp)
                        .alpha(if (submittingComplete) 0.5f else 1f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.badSoft)
                        .pcHoverHighlight(enabled = !submittingComplete)
                        .clickable(enabled = !submittingComplete) { onComplete("cancelled") }
                        .padding(horizontal = 12.dp),
                ) {
                    Text(
                        text = "Cancel",
                        color = colors.bad,
                        style = type.chip,
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    modifier = Modifier
                        .height(38.dp)
                        .alpha(if (submittingComplete) 0.65f else 1f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.accent)
                        .pcHoverHighlight(enabled = !submittingComplete)
                        .clickable(enabled = !submittingComplete) { onComplete("done") }
                        .padding(horizontal = 14.dp),
                ) {
                    if (submittingComplete) {
                        CircularProgressIndicator(
                            color = colors.onAccent,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(14.dp),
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
                        text = "Done",
                        color = colors.onAccent,
                        style = type.chip.copy(fontWeight = FontWeight.SemiBold),
                    )
                }
            }
        }
    }
}

@Composable
private fun HandoffIconChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val colors = LocalPcColors.current
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(36.dp)
            .alpha(if (enabled) 1f else 0.45f)
            .clip(RoundedCornerShape(11.dp))
            .background(colors.surfaceRaised)
            .border(0.5.dp, colors.hairline, RoundedCornerShape(11.dp))
            .pcHoverHighlight(enabled = enabled)
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = colors.text,
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
private fun HandoffToggleChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        modifier = Modifier
            .height(38.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (active) colors.accentSoft else colors.surfaceRaised)
            .border(
                width = 0.5.dp,
                color = if (active) colors.accent else colors.hairline,
                shape = RoundedCornerShape(12.dp),
            )
            .pcHoverHighlight()
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (active) colors.accent else colors.textDim,
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = label,
            color = if (active) colors.accent else colors.text,
            style = type.chip,
            maxLines = 1,
        )
    }
}

private const val DRAG_MOVE_THROTTLE_MS = 40L
private const val WHEEL_THROTTLE_MS = 50L
