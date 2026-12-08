package com.neekhar.pccontrol.feature.chat

import android.animation.ValueAnimator
import android.provider.Settings
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.receiveAsFlow
import kotlin.math.max
import kotlin.math.min

internal const val DEFAULT_STREAM_FADE_DURATION_MS = 240L
internal const val DEFAULT_STREAM_BLOCK_FADE_DURATION_MS = 220L
internal const val STREAM_FADE_COALESCE_WINDOW_NS = 12_000_000L // 12ms caps active chunks to ~20 even at 120fps
private const val STREAM_FINISH_PACING_MAX_REMAINING_CHARS = 600
private const val SETTLED_TIMESTAMP_NS = Long.MIN_VALUE
private const val PENDING_CLOCK_NS = 0L

/**
 * Smooth ease-out cubic curve (`1 - (1 - t)^3`) matching modern chat streaming reveal feel.
 */
internal fun easeOutCubic(fraction: Float): Float {
    val t = fraction.coerceIn(0f, 1f)
    val inv = 1f - t
    return 1f - (inv * inv * inv)
}

/**
 * Compute scaled fade duration in nanoseconds respecting system animator duration scale.
 * Returns `0L` when animations are disabled (`scale <= 0.01f`).
 */
internal fun scaleStreamingFadeDurationNs(
    baseDurationMs: Long,
    animationScale: Float,
): Long {
    if (baseDurationMs <= 0L || !animationScale.isFinite() || animationScale <= 0.01f) {
        return 0L
    }
    val clampedScale = animationScale.coerceIn(0.25f, 2.0f)
    return (baseDurationMs.toDouble() * clampedScale.toDouble() * 1_000_000.0).toLong().coerceAtLeast(1L)
}

/**
 * Compute the alpha value `[0f, 1f]` for a chunk/container that started fading at [startNs].
 */
internal fun computeStreamingFadeAlpha(
    startNs: Long,
    nowNs: Long,
    durationNs: Long,
): Float {
    if (durationNs <= 0L || startNs == SETTLED_TIMESTAMP_NS) return 1f
    if (startNs == PENDING_CLOCK_NS) return 0f
    val elapsed = nowNs - startNs
    if (elapsed <= 0L) return 0f
    if (elapsed >= durationNs) return 1f
    return easeOutCubic(elapsed.toFloat() / durationNs.toFloat())
}

internal data class FadeSpanChunk(
    val start: Int,
    val end: Int,
    val startNs: Long,
)

/**
 * Tracks newly revealed character ranges for a single streaming text block without ever
 * re-fading already-settled characters, even across Markdown inline delimiter closures
 * (`**bold**`, `` `code` ``, `[link](url)`).
 */
internal class TextFadeBuffer(
    initialText: String = "",
) {
    var lastText: String = initialText
        private set

    private val chunks = ArrayDeque<FadeSpanChunk>()

    fun activeChunksSnapshot(): List<FadeSpanChunk> =
        if (chunks.isEmpty()) emptyList() else chunks.toList()

    fun rebasePendingClock(firstFrameNs: Long) {
        if (chunks.isEmpty() || firstFrameNs == PENDING_CLOCK_NS) return
        for (i in 0 until chunks.size) {
            val c = chunks[i]
            if (c.startNs == PENDING_CLOCK_NS) {
                chunks[i] = c.copy(startNs = firstFrameNs)
            }
        }
    }

    fun pruneExpired(nowNs: Long, durationNs: Long) {
        if (chunks.isEmpty()) return
        if (durationNs <= 0L) {
            chunks.clear()
            return
        }
        while (chunks.isNotEmpty()) {
            val first = chunks.first()
            if (first.startNs != PENDING_CLOCK_NS && (nowNs - first.startNs) >= durationNs) {
                chunks.removeFirst()
            } else {
                break
            }
        }
    }

    fun hasActiveChunks(nowNs: Long, durationNs: Long): Boolean {
        pruneExpired(nowNs, durationNs)
        return chunks.isNotEmpty()
    }

    fun settle(text: String) {
        lastText = text
        chunks.clear()
    }

    fun update(newText: String, nowNs: Long, durationNs: Long): Boolean {
        pruneExpired(nowNs, durationNs)
        if (newText == lastText) return false
        if (durationNs <= 0L) {
            lastText = newText
            chunks.clear()
            return false
        }

        val prev = lastText
        if (prev.isEmpty()) {
            lastText = newText
            if (newText.isNotEmpty()) {
                appendChunk(0, newText.length, nowNs)
                return true
            }
            return false
        }

        if (newText.isEmpty()) {
            lastText = ""
            chunks.clear()
            return false
        }

        // 99% fast path: pure monotonic append.
        if (newText.length > prev.length && newText.startsWith(prev)) {
            appendChunk(prev.length, newText.length, nowNs)
            lastText = newText
            return true
        }

        // Pure prefix shrink (e.g. partial opening fence removed from text block).
        if (newText.length < prev.length && prev.startsWith(newText)) {
            clampChunks(newText.length)
            lastText = newText
            return false
        }

        val commonPrefix = commonPrefixLength(prev, newText)

        // Detect inline Markdown delimiter closure (e.g. `**hel` -> `hello`, `` `ls` `` -> `\u2009ls\u2009`,
        // `[Docs](https://...` -> `Docs`) so already-visible words keep their opacity and never flicker.
        val shift = detectDelimiterClosureShift(prev, newText, commonPrefix)
        if (shift != null) {
            val delta = shift.newSkip - shift.prevSkip
            shiftChunksAfter(
                pivot = commonPrefix + shift.prevSkip,
                minClampedStart = commonPrefix,
                delta = delta,
                maxEnd = newText.length,
            )
            val settledEnd = (commonPrefix + shift.newSkip + shift.matchLen).coerceIn(0, newText.length)
            lastText = newText
            if (settledEnd < newText.length) {
                appendChunk(settledEnd, newText.length, nowNs)
                return true
            }
            return false
        }

        // Block-prefix replacement (e.g. `"-"` -> `"Item"`, `"##"` -> `"Heading"`): fade the new block text cleanly.
        if (commonPrefix == 0 && prev.length <= 3) {
            chunks.clear()
            lastText = newText
            appendChunk(0, newText.length, nowNs)
            return true
        }

        // Safe fallback: preserve existing opacity across overlapping length, only fade newly extended tail.
        clampChunks(newText.length)
        val added = newText.length > prev.length
        if (added) {
            appendChunk(prev.length, newText.length, nowNs)
        }
        lastText = newText
        return added
    }

    private fun appendChunk(start: Int, end: Int, nowNs: Long) {
        if (end <= start) return
        val last = chunks.lastOrNull()
        val sameOrNearWindow = last != null &&
            last.end == start &&
            (
                (last.startNs == PENDING_CLOCK_NS && nowNs == PENDING_CLOCK_NS) ||
                    (last.startNs != PENDING_CLOCK_NS && nowNs != PENDING_CLOCK_NS && (nowNs - last.startNs) <= STREAM_FADE_COALESCE_WINDOW_NS)
                )
        if (sameOrNearWindow) {
            chunks[chunks.lastIndex] = last!!.copy(end = end)
        } else {
            chunks.addLast(FadeSpanChunk(start = start, end = end, startNs = nowNs))
        }
    }

    private fun clampChunks(maxEnd: Int) {
        if (chunks.isEmpty()) return
        val rebuilt = ArrayList<FadeSpanChunk>(chunks.size)
        for (c in chunks) {
            val clampedEnd = min(c.end, maxEnd)
            if (clampedEnd > c.start) {
                rebuilt.add(if (clampedEnd == c.end) c else c.copy(end = clampedEnd))
            }
        }
        chunks.clear()
        rebuilt.forEach { chunks.addLast(it) }
    }

    private fun shiftChunksAfter(
        pivot: Int,
        minClampedStart: Int,
        delta: Int,
        maxEnd: Int,
    ) {
        if (chunks.isEmpty()) return
        val rebuilt = ArrayList<FadeSpanChunk>(chunks.size)
        for (c in chunks) {
            val newStart = if (c.start >= pivot) {
                (c.start + delta).coerceAtLeast(minClampedStart)
            } else {
                c.start
            }
            val newEnd = if (c.end >= pivot) {
                (c.end + delta).coerceIn(minClampedStart, maxEnd)
            } else {
                min(c.end, maxEnd)
            }
            if (newEnd > newStart) {
                rebuilt.add(c.copy(start = newStart, end = newEnd))
            }
        }
        chunks.clear()
        rebuilt.forEach { chunks.addLast(it) }
    }

    private data class DelimiterShift(
        val prevSkip: Int,
        val newSkip: Int,
        val matchLen: Int,
    )

    private fun detectDelimiterClosureShift(
        prev: String,
        newText: String,
        commonPrefix: Int,
    ): DelimiterShift? {
        var best: DelimiterShift? = null
        val prevRem = prev.length - commonPrefix
        val newRem = newText.length - commonPrefix
        if (prevRem <= 0 || newRem <= 0) return null

        for (prevSkip in 0..4) {
            if (prevSkip >= prevRem) break
            for (newSkip in 0..2) {
                if (prevSkip == 0 && newSkip == 0) continue
                if (newSkip >= newRem) break
                val pStart = commonPrefix + prevSkip
                val nStart = commonPrefix + newSkip
                val maxPossible = min(prev.length - pStart, newText.length - nStart)
                var matched = 0
                while (matched < maxPossible && prev[pStart + matched] == newText[nStart + matched]) {
                    matched += 1
                }
                val meaningfulMatch = matched >= 2 ||
                    (matched >= 1 && (pStart + matched == prev.length || nStart + matched == newText.length))
                if (meaningfulMatch) {
                    if (best == null || matched > best.matchLen ||
                        (matched == best.matchLen && (prevSkip + newSkip) < (best.prevSkip + best.newSkip))
                    ) {
                        best = DelimiterShift(prevSkip = prevSkip, newSkip = newSkip, matchLen = matched)
                    }
                }
            }
        }
        return best
    }

    private fun commonPrefixLength(a: String, b: String): Int {
        val limit = min(a.length, b.length)
        var i = 0
        while (i < limit && a[i] == b[i]) {
            i += 1
        }
        return i
    }
}

private data class ActiveFadeSlice(
    val start: Int,
    val end: Int,
    val alpha: Float,
)

private fun SpanStyle.scaleVisualAlpha(alpha: Float): SpanStyle {
    val newColor = if (color != Color.Unspecified) color.copy(alpha = color.alpha * alpha) else Color.Unspecified
    val newBg = if (background != Color.Unspecified) background.copy(alpha = background.alpha * alpha) else Color.Unspecified
    return copy(color = newColor, background = newBg)
}

private fun TextLinkStyles.scaleVisualAlpha(alpha: Float): TextLinkStyles = TextLinkStyles(
    style = style?.scaleVisualAlpha(alpha),
    focusedStyle = focusedStyle?.scaleVisualAlpha(alpha),
    hoveredStyle = hoveredStyle?.scaleVisualAlpha(alpha),
    pressedStyle = pressedStyle?.scaleVisualAlpha(alpha),
)

/**
 * Applies per-chunk alpha fade-in to [source] without altering text characters, font metrics,
 * or wrapping. Preserves all existing `SpanStyle` colors, inline code backgrounds, syntax
 * highlights, search highlights, and `LinkAnnotation`s.
 *
 * Returns [source] verbatim (zero allocation) when no active fade chunks remain.
 */
internal fun applyStreamingFade(
    source: AnnotatedString,
    defaultTextColor: Color,
    chunks: List<FadeSpanChunk>,
    nowNs: Long,
    durationNs: Long,
): AnnotatedString {
    val len = source.text.length
    if (len == 0 || chunks.isEmpty() || durationNs <= 0L) return source

    val active = ArrayList<ActiveFadeSlice>(chunks.size)
    for (chunk in chunks) {
        val s = chunk.start.coerceIn(0, len)
        val e = chunk.end.coerceIn(0, len)
        if (e <= s) continue
        val alpha = computeStreamingFadeAlpha(chunk.startNs, nowNs, durationNs)
        if (alpha < 0.999f) {
            active.add(ActiveFadeSlice(start = s, end = e, alpha = alpha))
        }
    }
    if (active.isEmpty()) return source

    val fadeMinStart = active.minOf { it.start }
    val fadeMaxEnd = active.maxOf { it.end }

    val builder = AnnotatedString.Builder(len)
    builder.append(source.text)

    for (p in source.paragraphStyles) {
        builder.addStyle(p.item, p.start, p.end)
    }

    // Base foreground alpha for ranges that rely on Text(color = defaultTextColor) (e.g. code blocks).
    if (defaultTextColor != Color.Unspecified) {
        for (slice in active) {
            builder.addStyle(
                SpanStyle(color = defaultTextColor.copy(alpha = defaultTextColor.alpha * slice.alpha)),
                slice.start,
                slice.end,
            )
        }
    }

    // Preserve all existing SpanStyles in exact order, partitioning only color/background spans that overlap active slices.
    for (span in source.spanStyles) {
        val item = span.item
        val hasVisualColor = item.color != Color.Unspecified || item.background != Color.Unspecified
        if (!hasVisualColor || span.end <= fadeMinStart || span.start >= fadeMaxEnd) {
            builder.addStyle(item, span.start, span.end)
            continue
        }
        var cursor = span.start
        for (slice in active) {
            if (slice.end <= cursor) continue
            if (slice.start >= span.end) break
            if (slice.start > cursor) {
                builder.addStyle(item, cursor, min(slice.start, span.end))
            }
            val overlapStart = max(cursor, slice.start)
            val overlapEnd = min(span.end, slice.end)
            if (overlapEnd > overlapStart) {
                builder.addStyle(item.scaleVisualAlpha(slice.alpha), overlapStart, overlapEnd)
                cursor = overlapEnd
            }
        }
        if (cursor < span.end) {
            builder.addStyle(item, cursor, span.end)
        }
    }

    // Preserve LinkAnnotations, scaling link style colors/backgrounds across overlapping active fade slices.
    val linkAnnotations = source.getLinkAnnotations(0, len)
    for (ann in linkAnnotations) {
        val link = ann.item
        if (ann.end <= fadeMinStart || ann.start >= fadeMaxEnd) {
            addLinkRange(builder, link, ann.start, ann.end)
            continue
        }
        var cursor = ann.start
        for (slice in active) {
            if (slice.end <= cursor) continue
            if (slice.start >= ann.end) break
            if (slice.start > cursor) {
                addLinkRange(builder, link, cursor, min(slice.start, ann.end))
            }
            val overlapStart = max(cursor, slice.start)
            val overlapEnd = min(ann.end, slice.end)
            if (overlapEnd > overlapStart) {
                val fadedLink = when (link) {
                    is LinkAnnotation.Clickable -> LinkAnnotation.Clickable(
                        tag = link.tag,
                        styles = link.styles?.scaleVisualAlpha(slice.alpha),
                        linkInteractionListener = link.linkInteractionListener,
                    )

                    is LinkAnnotation.Url -> LinkAnnotation.Url(
                        url = link.url,
                        styles = link.styles?.scaleVisualAlpha(slice.alpha),
                        linkInteractionListener = link.linkInteractionListener,
                    )

                    else -> link
                }
                addLinkRange(builder, fadedLink, overlapStart, overlapEnd)
                cursor = overlapEnd
            }
        }
        if (cursor < ann.end) {
            addLinkRange(builder, link, cursor, ann.end)
        }
    }

    for (strAnn in source.getStringAnnotations(0, len)) {
        builder.addStringAnnotation(strAnn.tag, strAnn.item, strAnn.start, strAnn.end)
    }

    return builder.toAnnotatedString()
}

private fun addLinkRange(
    builder: AnnotatedString.Builder,
    link: LinkAnnotation,
    start: Int,
    end: Int,
) {
    when (link) {
        is LinkAnnotation.Clickable -> builder.addLink(link, start, end)
        is LinkAnnotation.Url -> builder.addLink(link, start, end)
        else -> Unit
    }
}

/**
 * Per-message streaming fade coordinator.
 *
 * Uses a single monotonic frame clock (`withFrameNanos`) and isolates snapshot-state reads
 * (`frameNowNs`) so only blocks currently fading recompose per frame while already-settled
 * paragraphs remain completely skipped by Compose.
 */
@Stable
internal class StreamingFadeSession(
    val textFadeDurationNs: Long,
    val blockFadeDurationNs: Long,
    captureInitialBaseline: Boolean,
    initialNowNs: Long = PENDING_CLOCK_NS,
) {
    var frameNowNs by mutableLongStateOf(initialNowNs)
        private set

    var isCapturingBaseline: Boolean = captureInitialBaseline
        private set

    private var lastTickNs: Long = initialNowNs
    private var hasPendingRebase: Boolean = false
    private val textBuffers = HashMap<String, TextFadeBuffer>()
    private val containerStarts = HashMap<String, Long>()
    internal val wakeChannel = Channel<Unit>(Channel.CONFLATED)

    val isEnabled: Boolean get() = textFadeDurationNs > 0L || blockFadeDurationNs > 0L

    fun finishBaselineCapture() {
        isCapturingBaseline = false
    }

    fun onFrame(nowNs: Long) {
        if (hasPendingRebase && nowNs != PENDING_CLOCK_NS) {
            for (buf in textBuffers.values) {
                buf.rebasePendingClock(nowNs)
            }
            val iter = containerStarts.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.value == PENDING_CLOCK_NS) {
                    entry.setValue(nowNs)
                }
            }
            hasPendingRebase = false
        }
        lastTickNs = nowNs
        frameNowNs = nowNs
    }

    private fun currentEventNs(): Long {
        val now = lastTickNs
        if (now == PENDING_CLOCK_NS) {
            hasPendingRebase = true
        }
        return now
    }

    fun syncText(
        key: String,
        plainText: String,
        settleIfNew: Boolean = false,
    ) {
        if (!isEnabled) return
        val nowNs = currentEventNs()
        val existing = textBuffers[key]
        if (existing == null) {
            val buf = TextFadeBuffer()
            if (isCapturingBaseline || settleIfNew) {
                buf.settle(plainText)
            } else {
                if (buf.update(plainText, nowNs, textFadeDurationNs)) {
                    wakeChannel.trySend(Unit)
                }
            }
            textBuffers[key] = buf
            return
        }
        if (isCapturingBaseline) {
            existing.settle(plainText)
        } else if (existing.update(plainText, nowNs, textFadeDurationNs)) {
            wakeChannel.trySend(Unit)
        }
    }

    fun hasActiveTextFade(key: String): Boolean {
        if (textFadeDurationNs <= 0L) return false
        val buf = textBuffers[key] ?: return false
        return buf.hasActiveChunks(lastTickNs, textFadeDurationNs)
    }

    fun renderFadedText(
        key: String,
        baseText: AnnotatedString,
        defaultColor: Color,
        nowNs: Long,
    ): AnnotatedString {
        if (textFadeDurationNs <= 0L) return baseText
        val buf = textBuffers[key] ?: return baseText
        buf.pruneExpired(nowNs, textFadeDurationNs)
        val chunks = buf.activeChunksSnapshot()
        if (chunks.isEmpty()) return baseText
        return applyStreamingFade(
            source = baseText,
            defaultTextColor = defaultColor,
            chunks = chunks,
            nowNs = nowNs,
            durationNs = textFadeDurationNs,
        )
    }

    /**
     * Registers a non-text container (code block card, table, divider, blockquote chrome, list marker).
     * Returns `true` if this registration just started a fresh entrance fade animation.
     */
    fun registerContainer(
        key: String,
        settleIfNew: Boolean = false,
    ): Boolean {
        if (blockFadeDurationNs <= 0L) return false
        if (containerStarts.containsKey(key)) return false
        if (isCapturingBaseline || settleIfNew) {
            containerStarts[key] = SETTLED_TIMESTAMP_NS
            return false
        }
        containerStarts[key] = currentEventNs()
        wakeChannel.trySend(Unit)
        return true
    }

    fun hasActiveContainerFade(key: String): Boolean {
        if (blockFadeDurationNs <= 0L) return false
        val start = containerStarts[key] ?: return false
        if (start == SETTLED_TIMESTAMP_NS) return false
        if (start != PENDING_CLOCK_NS && lastTickNs != PENDING_CLOCK_NS && (lastTickNs - start) >= blockFadeDurationNs) {
            containerStarts[key] = SETTLED_TIMESTAMP_NS
            return false
        }
        return true
    }

    fun containerAlpha(key: String, nowNs: Long): Float {
        if (blockFadeDurationNs <= 0L) return 1f
        val start = containerStarts[key] ?: return 1f
        if (start == SETTLED_TIMESTAMP_NS) return 1f
        val alpha = computeStreamingFadeAlpha(start, nowNs, blockFadeDurationNs)
        if (alpha >= 0.999f) {
            containerStarts[key] = SETTLED_TIMESTAMP_NS
            return 1f
        }
        return alpha
    }

    fun hasAnyActiveFades(nowNs: Long): Boolean {
        if (!isEnabled) return false
        for (buf in textBuffers.values) {
            if (buf.hasActiveChunks(nowNs, textFadeDurationNs)) return true
        }
        val iter = containerStarts.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            val start = entry.value
            if (start == SETTLED_TIMESTAMP_NS) continue
            if (start != PENDING_CLOCK_NS && nowNs != PENDING_CLOCK_NS && (nowNs - start) >= blockFadeDurationNs) {
                entry.setValue(SETTLED_TIMESTAMP_NS)
            } else {
                return true
            }
        }
        return false
    }

    fun settleAll() {
        for (buf in textBuffers.values) {
            buf.settle(buf.lastText)
        }
        val iter = containerStarts.entries.iterator()
        while (iter.hasNext()) {
            iter.next().setValue(SETTLED_TIMESTAMP_NS)
        }
        hasPendingRebase = false
    }
}

@Immutable
internal data class StreamingRevealState(
    val displayText: String,
    val fadeSession: StreamingFadeSession?,
    val isRevealingOrFading: Boolean,
    val wasEverStreaming: Boolean,
)

@Composable
internal fun rememberAnimationDurationScale(): Float {
    val context = LocalContext.current
    return remember(context) {
        val animatorsEnabled = runCatching { ValueAnimator.areAnimatorsEnabled() }.getOrDefault(true)
        if (!animatorsEnabled) {
            0f
        } else {
            runCatching {
                Settings.Global.getFloat(
                    context.contentResolver,
                    Settings.Global.ANIMATOR_DURATION_SCALE,
                    1f,
                )
            }.getOrDefault(1f)
        }
    }
}

internal fun computeStreamingRevealCharsPerSec(
    remainingChars: Int,
    finishing: Boolean = false,
): Float = when {
    remainingChars <= 0 -> 0f
    finishing -> max(240f, remainingChars / 0.16f)
    remainingChars <= 40 -> 120f
    remainingChars <= 300 -> max(120f, remainingChars / 0.36f)
    else -> max(840f, remainingChars / 0.22f)
}

internal fun nextStreamingRevealLength(
    targetText: String,
    currentLength: Int,
    stepChars: Int,
): Int {
    val len = targetText.length
    if (len <= 0 || currentLength >= len) return len
    val step = stepChars.coerceAtLeast(1)
    var next = (currentLength + step).coerceAtMost(len)
    if (next < len && step >= 2) {
        val lookaheadEnd = (next + 5).coerceAtMost(len)
        var boundary = -1
        for (i in next until lookaheadEnd) {
            val ch = targetText[i]
            if (ch == ' ' || ch == '\n' || ch == '\t') {
                boundary = i + 1
                break
            }
        }
        if (boundary > currentLength) {
            next = boundary
        }
    }
    if (next in 1 until len && targetText[next - 1].isHighSurrogate()) {
        next += 1
    }
    return next.coerceAtMost(len)
}

/**
 * Coordinates smooth word-paced reveal and per-chunk fade-in for streaming assistant messages,
 * settling seamlessly across the `STREAMING` -> `DONE` transition without visual pops.
 *
 * Historical (non-streaming) messages bypass pacing and fade tracking with zero overhead.
 */
@Composable
internal fun rememberStreamingRevealState(
    messageId: String,
    status: String,
    fullText: String,
    onRevealGrow: (() -> Unit)? = null,
): StreamingRevealState {
    val isStreaming = status == ChatStatuses.STREAMING
    val animScale = rememberAnimationDurationScale()
    val animationsEnabled = animScale > 0.01f
    val latestText by rememberUpdatedState(fullText)
    val latestStatus by rememberUpdatedState(status)
    val latestOnRevealGrow by rememberUpdatedState(onRevealGrow)

    var wasEverStreaming by remember(messageId) { mutableStateOf(isStreaming) }
    if (isStreaming && !wasEverStreaming) {
        wasEverStreaming = true
    }

    val initialDisplayedLen = remember(messageId) {
        if (isStreaming && animationsEnabled && fullText.length <= 400) 0 else fullText.length
    }
    var displayedLength by remember(messageId) { mutableIntStateOf(initialDisplayedLen) }
    var settledAfterStream by remember(messageId) { mutableStateOf(!isStreaming) }
    if (isStreaming && settledAfterStream) {
        settledAfterStream = false
    }

    val fadeSession = remember(messageId, animScale, wasEverStreaming) {
        if (!wasEverStreaming || !animationsEnabled) {
            null
        } else {
            StreamingFadeSession(
                textFadeDurationNs = scaleStreamingFadeDurationNs(DEFAULT_STREAM_FADE_DURATION_MS, animScale),
                blockFadeDurationNs = scaleStreamingFadeDurationNs(DEFAULT_STREAM_BLOCK_FADE_DURATION_MS, animScale),
                captureInitialBaseline = initialDisplayedLen > 0,
            )
        }
    }

    LaunchedEffect(messageId, fadeSession, animationsEnabled, wasEverStreaming) {
        if (!wasEverStreaming || !animationsEnabled || fadeSession == null) {
            displayedLength = latestText.length
            settledAfterStream = true
            return@LaunchedEffect
        }

        var lastNotifiedLen = displayedLength

        while (true) {
            val streamingNow = latestStatus == ChatStatuses.STREAMING
            val target = latestText

            if (displayedLength > target.length) {
                displayedLength = target.length
                lastNotifiedLen = displayedLength
            }

            // If streaming ended with a massive buffered tail, reveal it at once so it fades cleanly as one chunk.
            var justSnappedTail = false
            if (!streamingNow && (target.length - displayedLength) > STREAM_FINISH_PACING_MAX_REMAINING_CHARS) {
                displayedLength = target.length
                lastNotifiedLen = displayedLength
                latestOnRevealGrow?.invoke()
                justSnappedTail = true
            }

            val needReveal = displayedLength < target.length
            val needFade = fadeSession.hasAnyActiveFades(fadeSession.frameNowNs)

            if (!needReveal && !needFade && !justSnappedTail) {
                if (!streamingNow) {
                    fadeSession.settleAll()
                    settledAfterStream = true
                    return@LaunchedEffect
                }
                // Idle between SSE deltas: suspend with zero CPU / zero frame ticks until text, status, or fade wakes us.
                val observedLen = displayedLength
                val observedStatus = latestStatus
                merge(
                    snapshotFlow { latestText.length != observedLen || latestStatus != observedStatus }
                        .filter { it }
                        .map { Unit },
                    fadeSession.wakeChannel.receiveAsFlow(),
                ).first()
                continue
            }

            var lastFrameNs = 0L
            var charAccumulator = 0f
            var extraGraceFrames = if (justSnappedTail) 2 else 0

            while (true) {
                val frameNs = withFrameNanos { it }
                fadeSession.onFrame(frameNs)

                val curStreaming = latestStatus == ChatStatuses.STREAMING
                val curTarget = latestText

                if (displayedLength > curTarget.length) {
                    displayedLength = curTarget.length
                    lastNotifiedLen = displayedLength
                }

                if (!curStreaming && (curTarget.length - displayedLength) > STREAM_FINISH_PACING_MAX_REMAINING_CHARS) {
                    displayedLength = curTarget.length
                    lastNotifiedLen = displayedLength
                    latestOnRevealGrow?.invoke()
                    extraGraceFrames = 2
                }

                val remaining = curTarget.length - displayedLength
                if (remaining > 0) {
                    val dtSec = if (lastFrameNs == 0L) {
                        1f / 60f
                    } else {
                        ((frameNs - lastFrameNs) / 1_000_000_000f).coerceIn(0.004f, 0.05f)
                    }
                    lastFrameNs = frameNs

                    val charsPerSec = computeStreamingRevealCharsPerSec(
                        remainingChars = remaining,
                        finishing = !curStreaming,
                    )
                    charAccumulator += charsPerSec * dtSec
                    val wholeChars = charAccumulator.toInt()
                    if (wholeChars > 0) {
                        charAccumulator -= wholeChars
                        val prevLen = displayedLength
                        val nextLen = nextStreamingRevealLength(curTarget, prevLen, wholeChars)
                        if (nextLen != prevLen) {
                            displayedLength = nextLen
                            // Yield at least 2 frames after advancing text so composition registers new fade chunks.
                            extraGraceFrames = 2
                            val crossedNewline = curTarget.indexOf('\n', startIndex = prevLen) in prevLen until nextLen
                            if (crossedNewline || (nextLen - lastNotifiedLen) >= 48 || nextLen == curTarget.length) {
                                lastNotifiedLen = nextLen
                                latestOnRevealGrow?.invoke()
                            }
                        }
                    }
                } else {
                    lastFrameNs = frameNs
                    if (extraGraceFrames > 0) {
                        extraGraceFrames -= 1
                    }
                }

                val stillRevealing = displayedLength < latestText.length
                val stillFading = fadeSession.hasAnyActiveFades(frameNs)
                if (!stillRevealing && !stillFading && extraGraceFrames <= 0) {
                    if (latestStatus != ChatStatuses.STREAMING) {
                        fadeSession.settleAll()
                        settledAfterStream = true
                        return@LaunchedEffect
                    }
                    break
                }
            }
        }
    }

    if (!wasEverStreaming || !animationsEnabled || settledAfterStream) {
        return StreamingRevealState(
            displayText = fullText,
            fadeSession = null,
            isRevealingOrFading = false,
            wasEverStreaming = wasEverStreaming,
        )
    }

    val clamped = displayedLength.coerceIn(0, fullText.length)
    val display = if (clamped >= fullText.length) fullText else fullText.substring(0, clamped)
    return StreamingRevealState(
        displayText = display,
        fadeSession = fadeSession,
        isRevealingOrFading = isStreaming || clamped < fullText.length || !settledAfterStream,
        wasEverStreaming = wasEverStreaming,
    )
}

/**
 * Renders a Markdown/code `AnnotatedString` with isolated per-frame fade updates.
 * Keeps a single stable `Text` composition slot across streaming -> settled -> done,
 * and settled blocks never read `fadeSession.frameNowNs` so Compose skips them per frame.
 */
@Composable
internal fun StreamingFadeText(
    baseText: AnnotatedString,
    defaultColor: Color,
    blockKey: String,
    fadeSession: StreamingFadeSession?,
    style: TextStyle,
    modifier: Modifier = Modifier,
    settleIfNew: Boolean = false,
) {
    val rendered = if (fadeSession != null && fadeSession.isEnabled) {
        remember(blockKey, baseText.text, fadeSession, settleIfNew) {
            fadeSession.syncText(blockKey, baseText.text, settleIfNew = settleIfNew)
        }
        if (fadeSession.hasActiveTextFade(blockKey)) {
            fadeSession.renderFadedText(
                key = blockKey,
                baseText = baseText,
                defaultColor = defaultColor,
                nowNs = fadeSession.frameNowNs,
            )
        } else {
            baseText
        }
    } else {
        baseText
    }

    Text(
        text = rendered,
        color = defaultColor,
        style = style,
        modifier = modifier,
    )
}

/**
 * Computes isolated GPU entrance alpha `[0f, 1f]` for a non-text chrome element (blockquote bar/bg,
 * list bullet/marker) without re-composing once settled.
 */
@Composable
internal fun rememberStreamingContainerAlpha(
    blockKey: String,
    fadeSession: StreamingFadeSession?,
    settleIfNew: Boolean = false,
): Float {
    if (fadeSession == null || !fadeSession.isEnabled) return 1f
    remember(blockKey, fadeSession, settleIfNew) {
        fadeSession.registerContainer(blockKey, settleIfNew = settleIfNew)
    }
    return if (fadeSession.hasActiveContainerFade(blockKey)) {
        fadeSession.containerAlpha(blockKey, fadeSession.frameNowNs)
    } else {
        1f
    }
}

/**
 * Applies GPU-only entrance fade (`graphicsLayer { alpha = ... }`) directly onto a block's
 * existing modifier without introducing wrapper nodes that could reset child state.
 */
@Composable
internal fun Modifier.streamingFadeAlpha(
    blockKey: String,
    fadeSession: StreamingFadeSession?,
    settleIfNew: Boolean = false,
): Modifier {
    if (fadeSession == null || !fadeSession.isEnabled) return this
    remember(blockKey, fadeSession, settleIfNew) {
        fadeSession.registerContainer(blockKey, settleIfNew = settleIfNew)
    }
    if (!fadeSession.hasActiveContainerFade(blockKey)) return this
    return this.graphicsLayer {
        alpha = if (fadeSession.hasActiveContainerFade(blockKey)) {
            fadeSession.containerAlpha(blockKey, fadeSession.frameNowNs)
        } else {
            1f
        }
    }
}
