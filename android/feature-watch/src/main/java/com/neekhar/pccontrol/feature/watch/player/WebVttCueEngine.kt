package com.neekhar.pccontrol.feature.watch.player

import androidx.compose.runtime.Immutable

/**
 * In-memory WebVTT / SRT cue parsed for zero-reload Compose subtitle rendering.
 *
 * Mirrors `web/src/lib/vtt.ts`:
 * - Splits on blank or whitespace-only lines (`\n[ \t]*\n+`) after normalizing `\r\n` and `\r`.
 * - Ignores WebVTT metadata headers (`WEBVTT`, `NOTE`, `STYLE`, `REGION`) only when followed
 *   by whitespace or end-of-line so cue IDs like `Note1` are never dropped.
 * - Discards malformed cues with `endMs <= startMs`.
 * - Precomputes prefix `maxEndMsUpTo` so backward interval scans never miss long/overlapping
 *   cues on playback, seek, or rewind (eliminating Media3 1.8.0 SubtitleExtractor rewind drops).
 */
@Immutable
data class ParsedSubtitleCue(
    val index: Int,
    val startMs: Long,
    val endMs: Long,
    val lines: List<String>,
    val maxEndMsUpTo: Long = endMs,
)

object WebVttCueEngine {
    private val BLOCK_SPLIT_RE = Regex("""\n[ \t]*\n+""")
    private val NON_CUE_HEADER_RE = Regex("""^(?:WEBVTT|NOTE|STYLE|REGION)(?:\s|$)""", RegexOption.IGNORE_CASE)
    private val TIMING_RE = Regex(
        """^(?:(\d{1,3}):)?(\d{2}):(\d{2})[.,](\d{1,3})\s*-->\s*(?:(\d{1,3}):)?(\d{2}):(\d{2})[.,](\d{1,3})""",
    )
    private val ASS_TAG_RE = Regex("""\{\\[^}]*\}""")
    private val HTML_TAG_RE = Regex("""<[^>]+>""")

    private fun toMs(h: String?, m: String, s: String, ms: String): Long {
        val hours = h?.toLongOrNull() ?: 0L
        val mins = m.toLongOrNull() ?: 0L
        val secs = s.toLongOrNull() ?: 0L
        val millis = ms.padEnd(3, '0').take(3).toLongOrNull() ?: 0L
        return ((hours * 3600L) + (mins * 60L) + secs) * 1000L + millis
    }

    private fun decodeHtmlEntities(input: String): String {
        if (!input.contains('&')) return input
        return input
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&nbsp;", " ")
    }

    private fun cleanCueLine(raw: String): String {
        val stripped = raw
            .replace(ASS_TAG_RE, "")
            .replace(HTML_TAG_RE, "")
        return decodeHtmlEntities(stripped).trim()
    }

    fun parseVttOrSrt(rawText: String): List<ParsedSubtitleCue> {
        if (rawText.isBlank()) return emptyList()
        val normalized = rawText
            .removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace("\r", "\n")

        val blocks = normalized.split(BLOCK_SPLIT_RE)
        val parsed = ArrayList<ParsedSubtitleCue>(minOf(blocks.size, 2048))
        var cueIdx = 1

        for (rawBlock in blocks) {
            val block = rawBlock.trim()
            if (block.isEmpty()) continue
            val lines = block.split('\n')
            if (lines.isEmpty()) continue
            if (NON_CUE_HEADER_RE.containsMatchIn(lines[0].trim())) {
                continue
            }

            var timingLineIdx = -1
            var match: MatchResult? = null
            val limit = minOf(lines.size, 3)
            for (i in 0 until limit) {
                val m = TIMING_RE.find(lines[i].trim())
                if (m != null) {
                    timingLineIdx = i
                    match = m
                    break
                }
            }
            if (match == null || timingLineIdx < 0) continue

            val g = match.groupValues
            val startMs = toMs(g[1].ifEmpty { null }, g[2], g[3], g[4])
            val endMs = toMs(g[5].ifEmpty { null }, g[6], g[7], g[8])
            if (endMs <= startMs) continue

            val textLines = lines.subList(timingLineIdx + 1, lines.size)
                .map(::cleanCueLine)
                .filter { it.isNotEmpty() }
            if (textLines.isEmpty()) continue

            parsed.add(
                ParsedSubtitleCue(
                    index = cueIdx++,
                    startMs = startMs,
                    endMs = endMs,
                    lines = textLines,
                ),
            )
        }

        if (parsed.isEmpty()) return emptyList()
        parsed.sortWith(compareBy<ParsedSubtitleCue>({ it.startMs }, { it.index }))

        var runningMaxEnd = 0L
        val out = ArrayList<ParsedSubtitleCue>(parsed.size)
        for (cue in parsed) {
            if (cue.endMs > runningMaxEnd) {
                runningMaxEnd = cue.endMs
            }
            out.add(cue.copy(maxEndMsUpTo = runningMaxEnd))
        }
        return out
    }

    /**
     * Find all active cues at `positionMs` given signed `offsetMs`.
     *
     * Sign convention matches `server/subsync.py` & `web/src/lib/vtt.ts`:
     * positive `offsetMs` delays subtitles (appear later), so lookup time is `positionMs - offsetMs`.
     * Uses half-open `[startMs, endMs)` intervals so adjacent cues never double-stack.
     */
    fun findActiveCues(
        cues: List<ParsedSubtitleCue>,
        positionMs: Long,
        offsetMs: Long,
    ): List<ParsedSubtitleCue> {
        if (cues.isEmpty()) return emptyList()
        val lookupMs = positionMs - offsetMs
        if (lookupMs < 0L) return emptyList()

        var lo = 0
        var hi = cues.lastIndex
        var rightIdx = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (cues[mid].startMs <= lookupMs) {
                rightIdx = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        if (rightIdx < 0) return emptyList()

        val activeReversed = ArrayList<ParsedSubtitleCue>(4)
        for (i in rightIdx downTo 0) {
            val c = cues[i]
            if (c.maxEndMsUpTo <= lookupMs) break
            if (lookupMs >= c.startMs && lookupMs < c.endMs) {
                activeReversed.add(c)
            }
        }
        if (activeReversed.size > 1) {
            activeReversed.reverse()
        }
        return activeReversed
    }

    /**
     * Computes the earliest future subtitle boundary (`> positionMs`, in media-timeline ms)
     * where the active cue set can change — either the earliest `endMs` of any currently active
     * cue or the `startMs` of the next upcoming cue, shifted into media time by `+ offsetMs`.
     * Returns `null` when no future cue transitions remain.
     */
    fun nextCueBoundaryMs(
        cues: List<ParsedSubtitleCue>,
        positionMs: Long,
        offsetMs: Long,
    ): Long? {
        if (cues.isEmpty()) return null
        val lookupMs = positionMs - offsetMs

        var lo = 0
        var hi = cues.lastIndex
        var rightIdx = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (cues[mid].startMs <= lookupMs) {
                rightIdx = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }

        var earliestLookupBoundary = Long.MAX_VALUE

        val nextIdx = rightIdx + 1
        if (nextIdx <= cues.lastIndex) {
            earliestLookupBoundary = minOf(earliestLookupBoundary, cues[nextIdx].startMs)
        }

        if (rightIdx >= 0) {
            for (i in rightIdx downTo 0) {
                val c = cues[i]
                if (c.maxEndMsUpTo <= lookupMs) break
                if (lookupMs >= c.startMs && lookupMs < c.endMs) {
                    earliestLookupBoundary = minOf(earliestLookupBoundary, c.endMs)
                }
            }
        }

        if (earliestLookupBoundary == Long.MAX_VALUE) return null
        return earliestLookupBoundary + offsetMs
    }

    /**
     * Wall-clock milliseconds to sleep until the next subtitle cue boundary, scaled by
     * [playbackSpeed] with a small 12 ms cushion so ExoPlayer's position is past the boundary
     * when we wake. Clamped to `[minDelayMs, maxDelayMs]`.
     */
    fun delayUntilNextBoundaryMs(
        cues: List<ParsedSubtitleCue>,
        positionMs: Long,
        offsetMs: Long,
        playbackSpeed: Float = 1.0f,
        minDelayMs: Long = 16L,
        maxDelayMs: Long = 5_000L,
    ): Long {
        val nextBoundary = nextCueBoundaryMs(cues, positionMs, offsetMs) ?: return maxDelayMs
        val mediaDeltaMs = (nextBoundary - positionMs).coerceAtLeast(0L)
        val safeSpeed = if (playbackSpeed.isFinite() && playbackSpeed > 0.05f) playbackSpeed else 1.0f
        val wallMs = ((mediaDeltaMs.toDouble() / safeSpeed.toDouble()).toLong()) + 12L
        return wallMs.coerceIn(minDelayMs, maxDelayMs)
    }
}
