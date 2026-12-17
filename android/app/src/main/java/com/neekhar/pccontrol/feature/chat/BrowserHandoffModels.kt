package com.neekhar.pccontrol.feature.chat

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.net.URI
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt

@Immutable
@Serializable
data class HandoffViewport(
    val width: Int = 1280,
    val height: Int = 800,
)

@Immutable
@Serializable
data class ViewportRect(
    val x: Float = 0f,
    val y: Float = 0f,
    val width: Float = 0f,
    val height: Float = 0f,
) {
    val isValid: Boolean
        get() = width > 0f && height > 0f
}

/**
 * Shared contract with `helium-pilot` (`HandoffSessionSummary`) via `pc-api`
 * (`/pc/api/browser-handoff/...` and SSE `browser_handoff` events).
 */
@Immutable
@Serializable
data class BrowserHandoffSession(
    val id: String,
    @SerialName("tab_id") val tabId: String = "",
    val url: String = "",
    val title: String = "",
    val domain: String = "",
    val reason: String = "",
    val status: String = "active",
    val viewport: HandoffViewport = HandoffViewport(),
    @SerialName("captcha_rect") val captchaRect: ViewportRect? = null,
    @SerialName("created_at") val createdAt: Long = 0L,
    @SerialName("expires_at") val expiresAt: Long = 0L,
    @SerialName("timed_out_wait") val timedOutWait: Boolean = false,
) {
    val isActive: Boolean
        get() = status.equals("active", ignoreCase = true)

    val displayDomain: String
        get() = domain.trim().ifEmpty {
            runCatching { URI(url).host.orEmpty().trim() }.getOrDefault("")
        }.ifEmpty { "Browser" }

    val safeViewportWidth: Int
        get() = viewport.width.takeIf { it in 100..8192 } ?: 1280

    val safeViewportHeight: Int
        get() = viewport.height.takeIf { it in 100..8192 } ?: 800
}

@Serializable
data class BrowserHandoffActiveResponse(
    val sessions: List<BrowserHandoffSession> = emptyList(),
    val reachable: Boolean = true,
)

@Serializable
data class BrowserHandoffFrame(
    val seq: Long = 0L,
    val b64: String = "",
    val width: Int = 0,
    val height: Int = 0,
    @SerialName("device_width") val deviceWidth: Int = 0,
    @SerialName("device_height") val deviceHeight: Int = 0,
    @SerialName("timestamp_ms") val timestampMs: Long = 0L,
)

@Serializable
data class BrowserHandoffInputEvent(
    val type: String,
    val x: Int? = null,
    val y: Int? = null,
    val button: String? = null,
    val deltaX: Int? = null,
    val deltaY: Int? = null,
    val text: String? = null,
    val key: String? = null,
)

@Serializable
data class BrowserHandoffInputRequest(
    val event: BrowserHandoffInputEvent? = null,
    val events: List<BrowserHandoffInputEvent>? = null,
)

@Serializable
data class BrowserHandoffCompleteRequest(
    val status: String,
    val note: String? = null,
)

sealed interface HandoffStreamEvent {
    data class ConnectionChanged(
        val connected: Boolean,
        val error: String? = null,
    ) : HandoffStreamEvent

    data class State(
        val session: BrowserHandoffSession,
    ) : HandoffStreamEvent

    data class Frame(
        val seq: Long,
        val bitmap: ImageBitmap,
        val width: Int,
        val height: Int,
        val deviceWidth: Int,
        val deviceHeight: Int,
        val timestampMs: Long,
    ) : HandoffStreamEvent

    data object Closed : HandoffStreamEvent
}

@Immutable
data class HandoffFitMetrics(
    val fitScale: Float,
    val fittedWidth: Float,
    val fittedHeight: Float,
    val originX: Float,
    val originY: Float,
)

/**
 * Pure geometry and formatting helpers for [BrowserHandoffSheet] and [BrowserHandoffCard].
 */
object BrowserHandoffGeometry {
    const val MIN_ZOOM = 1f
    const val MAX_ZOOM = 5f

    fun fitMetrics(
        canvasWidthPx: Float,
        canvasHeightPx: Float,
        viewportWidth: Int,
        viewportHeight: Int,
    ): HandoffFitMetrics {
        val cw = canvasWidthPx.coerceAtLeast(1f)
        val ch = canvasHeightPx.coerceAtLeast(1f)
        val vw = viewportWidth.coerceAtLeast(1).toFloat()
        val vh = viewportHeight.coerceAtLeast(1).toFloat()
        val fitScale = min(cw / vw, ch / vh)
        val fittedW = vw * fitScale
        val fittedH = vh * fitScale
        val originX = (cw - fittedW) / 2f
        val originY = (ch - fittedH) / 2f
        return HandoffFitMetrics(
            fitScale = fitScale,
            fittedWidth = fittedW,
            fittedHeight = fittedH,
            originX = originX,
            originY = originY,
        )
    }

    /**
     * Maps a touch coordinate `(touchX, touchY)` in canvas container pixels — accounting for
     * aspect-fit letterboxing, current zoom [scale], and pan `(offsetX, offsetY)` — to exact
     * browser viewport coordinates clamped to `[0, viewportWidth] x [0, viewportHeight]`.
     */
    fun screenToViewport(
        touchX: Float,
        touchY: Float,
        canvasWidthPx: Float,
        canvasHeightPx: Float,
        viewportWidth: Int,
        viewportHeight: Int,
        scale: Float,
        offsetX: Float,
        offsetY: Float,
    ): Pair<Int, Int> {
        val safeScale = scale.coerceAtLeast(0.1f)
        val metrics = fitMetrics(canvasWidthPx, canvasHeightPx, viewportWidth, viewportHeight)
        val halfW = canvasWidthPx / 2f
        val halfH = canvasHeightPx / 2f
        val unscaledX = (touchX - halfW - offsetX) / safeScale + halfW
        val unscaledY = (touchY - halfH - offsetY) / safeScale + halfH
        val vx = ((unscaledX - metrics.originX) / metrics.fitScale).roundToInt().coerceIn(0, viewportWidth)
        val vy = ((unscaledY - metrics.originY) / metrics.fitScale).roundToInt().coerceIn(0, viewportHeight)
        return vx to vy
    }

    /**
     * Clamps pan offsets so the scaled browser frame stays within view without panning into
     * empty black letterbox space.
     */
    fun clampPanOffset(
        scale: Float,
        offsetX: Float,
        offsetY: Float,
        canvasWidthPx: Float,
        canvasHeightPx: Float,
        viewportWidth: Int,
        viewportHeight: Int,
    ): Pair<Float, Float> {
        val metrics = fitMetrics(canvasWidthPx, canvasHeightPx, viewportWidth, viewportHeight)
        val limX = ((metrics.fittedWidth * scale - canvasWidthPx) / 2f).coerceAtLeast(0f)
        val limY = ((metrics.fittedHeight * scale - canvasHeightPx) / 2f).coerceAtLeast(0f)
        return offsetX.coerceIn(-limX, limX) to offsetY.coerceIn(-limY, limY)
    }

    /**
     * Computes `(targetScale, targetOffsetX, targetOffsetY)` to smoothly zoom and center onto
     * [rect] (e.g., a CAPTCHA widget) with comfortable padding.
     */
    fun computeCaptchaZoomTarget(
        rect: ViewportRect,
        canvasWidthPx: Float,
        canvasHeightPx: Float,
        viewportWidth: Int,
        viewportHeight: Int,
        paddingRatio: Float = 0.25f,
        maxZoom: Float = MAX_ZOOM,
    ): Triple<Float, Float, Float> {
        if (!rect.isValid || canvasWidthPx <= 1f || canvasHeightPx <= 1f) {
            return Triple(MIN_ZOOM, 0f, 0f)
        }
        val metrics = fitMetrics(canvasWidthPx, canvasHeightPx, viewportWidth, viewportHeight)
        val paddedW = (rect.width * (1f + 2f * paddingRatio)).coerceAtLeast(1f)
        val paddedH = (rect.height * (1f + 2f * paddingRatio)).coerceAtLeast(1f)
        val rawScale = min(
            canvasWidthPx / (paddedW * metrics.fitScale),
            canvasHeightPx / (paddedH * metrics.fitScale),
        )
        val targetScale = rawScale.coerceIn(1.5f, maxZoom)
        val centerX = metrics.originX + (rect.x + rect.width / 2f) * metrics.fitScale
        val centerY = metrics.originY + (rect.y + rect.height / 2f) * metrics.fitScale
        val rawOffsetX = -(centerX - canvasWidthPx / 2f) * targetScale
        val rawOffsetY = -(centerY - canvasHeightPx / 2f) * targetScale
        val (clampedX, clampedY) = clampPanOffset(
            scale = targetScale,
            offsetX = rawOffsetX,
            offsetY = rawOffsetY,
            canvasWidthPx = canvasWidthPx,
            canvasHeightPx = canvasHeightPx,
            viewportWidth = viewportWidth,
            viewportHeight = viewportHeight,
        )
        return Triple(targetScale, clampedX, clampedY)
    }

    fun remainingSeconds(expiresAtMs: Long, nowMs: Long): Int? {
        if (expiresAtMs <= 0L) return null
        return ((expiresAtMs - nowMs).coerceAtLeast(0L) / 1000L).toInt()
    }

    fun formatCountdown(remainingSec: Int): String {
        val clamped = remainingSec.coerceAtLeast(0)
        val mm = clamped / 60
        val ss = clamped % 60
        return String.format(Locale.US, "%02d:%02d", mm, ss)
    }
}
