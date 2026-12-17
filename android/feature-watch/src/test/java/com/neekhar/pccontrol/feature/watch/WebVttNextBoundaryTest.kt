package com.neekhar.pccontrol.feature.watch

import com.neekhar.pccontrol.feature.watch.player.ParsedSubtitleCue
import com.neekhar.pccontrol.feature.watch.player.WebVttCueEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebVttNextBoundaryTest {

    private fun cue(index: Int, startMs: Long, endMs: Long, text: String = "Line $index") =
        ParsedSubtitleCue(index = index, startMs = startMs, endMs = endMs, lines = listOf(text), maxEndMsUpTo = endMs)

    private fun parseSample(vtt: String): List<ParsedSubtitleCue> = WebVttCueEngine.parseVttOrSrt(vtt)

    @Test
    fun `nextCueBoundaryMs handles before first cue, inside cue, gaps, and after last cue`() {
        val cues = parseSample(
            """
            WEBVTT

            00:00:05.000 --> 00:00:08.500
            First line

            00:00:12.000 --> 00:00:15.000
            Second line
            """.trimIndent(),
        )
        assertEquals(2, cues.size)

        // Before first cue -> wakes at first startMs
        assertEquals(5_000L, WebVttCueEngine.nextCueBoundaryMs(cues, positionMs = 1_000L, offsetMs = 0L))
        // Right at start of first cue -> wakes at first endMs
        assertEquals(8_500L, WebVttCueEngine.nextCueBoundaryMs(cues, positionMs = 5_000L, offsetMs = 0L))
        // Mid first cue -> wakes at first endMs
        assertEquals(8_500L, WebVttCueEngine.nextCueBoundaryMs(cues, positionMs = 6_200L, offsetMs = 0L))
        // In gap between cues -> wakes at second startMs
        assertEquals(12_000L, WebVttCueEngine.nextCueBoundaryMs(cues, positionMs = 8_500L, offsetMs = 0L))
        assertEquals(12_000L, WebVttCueEngine.nextCueBoundaryMs(cues, positionMs = 10_000L, offsetMs = 0L))
        // Inside second cue -> wakes at second endMs
        assertEquals(15_000L, WebVttCueEngine.nextCueBoundaryMs(cues, positionMs = 14_000L, offsetMs = 0L))
        // At or after last endMs -> null
        assertNull(WebVttCueEngine.nextCueBoundaryMs(cues, positionMs = 15_000L, offsetMs = 0L))
        assertNull(WebVttCueEngine.nextCueBoundaryMs(cues, positionMs = 30_000L, offsetMs = 0L))
        assertNull(WebVttCueEngine.nextCueBoundaryMs(emptyList(), positionMs = 0L, offsetMs = 0L))
    }

    @Test
    fun `nextCueBoundaryMs picks earliest boundary across overlapping cues`() {
        val cues = parseSample(
            """
            WEBVTT

            00:00:02.000 --> 00:00:10.000
            Long top caption

            00:00:04.000 --> 00:00:06.000
            Short speaker line

            00:00:07.500 --> 00:00:09.000
            Second overlapping speaker
            """.trimIndent(),
        )

        // At 3.0s: first cue active (ends 10s), next cue starts at 4s -> picks 4s
        assertEquals(4_000L, WebVttCueEngine.nextCueBoundaryMs(cues, positionMs = 3_000L, offsetMs = 0L))
        // At 5.0s: both cues active (end 10s & 6s), next cue starts at 7.5s -> picks 6s
        assertEquals(6_000L, WebVttCueEngine.nextCueBoundaryMs(cues, positionMs = 5_000L, offsetMs = 0L))
        // At 6.0s: long cue still active (ends 10s), next cue starts at 7.5s -> picks 7.5s
        assertEquals(7_500L, WebVttCueEngine.nextCueBoundaryMs(cues, positionMs = 6_000L, offsetMs = 0L))
        // At 8.0s: cues ending at 9s and 10s -> picks 9s
        assertEquals(9_000L, WebVttCueEngine.nextCueBoundaryMs(cues, positionMs = 8_000L, offsetMs = 0L))
        // At 9.0s: only long cue remains (ends 10s) -> picks 10s
        assertEquals(10_000L, WebVttCueEngine.nextCueBoundaryMs(cues, positionMs = 9_000L, offsetMs = 0L))
    }

    @Test
    fun `nextCueBoundaryMs shifts boundaries accurately with positive and negative subtitle offsets`() {
        val cues = parseSample(
            """
            WEBVTT

            00:00:05.000 --> 00:00:08.000
            Offset test
            """.trimIndent(),
        )

        // Positive +2000ms offset delays subtitles: appears at 7s, clears at 10s
        assertEquals(7_000L, WebVttCueEngine.nextCueBoundaryMs(cues, positionMs = 1_000L, offsetMs = 2_000L))
        assertEquals(10_000L, WebVttCueEngine.nextCueBoundaryMs(cues, positionMs = 7_500L, offsetMs = 2_000L))
        assertNull(WebVttCueEngine.nextCueBoundaryMs(cues, positionMs = 10_000L, offsetMs = 2_000L))

        // Negative -1500ms offset advances subtitles: appears at 3.5s, clears at 6.5s
        assertEquals(3_500L, WebVttCueEngine.nextCueBoundaryMs(cues, positionMs = 1_000L, offsetMs = -1_500L))
        assertEquals(6_500L, WebVttCueEngine.nextCueBoundaryMs(cues, positionMs = 4_000L, offsetMs = -1_500L))
        assertNull(WebVttCueEngine.nextCueBoundaryMs(cues, positionMs = 6_500L, offsetMs = -1_500L))
    }

    @Test
    fun `delayUntilNextBoundaryMs scales by playback speed and clamps cleanly`() {
        val cues = parseSample(
            """
            WEBVTT

            00:00:04.000 --> 00:00:06.000
            Speed test
            """.trimIndent(),
        )

        // 2000ms media delta at 1.0x -> 2000 + 12 = 2012ms
        assertEquals(
            2_012L,
            WebVttCueEngine.delayUntilNextBoundaryMs(cues, positionMs = 2_000L, offsetMs = 0L, playbackSpeed = 1.0f),
        )
        // 2000ms media delta at 2.0x -> 1000 + 12 = 1012ms
        assertEquals(
            1_012L,
            WebVttCueEngine.delayUntilNextBoundaryMs(cues, positionMs = 2_000L, offsetMs = 0L, playbackSpeed = 2.0f),
        )
        // 2000ms media delta at 0.5x -> 4000 + 12 = 4012ms
        assertEquals(
            4_012L,
            WebVttCueEngine.delayUntilNextBoundaryMs(cues, positionMs = 2_000L, offsetMs = 0L, playbackSpeed = 0.5f),
        )
        // Invalid speed falls back to 1.0x
        assertEquals(
            2_012L,
            WebVttCueEngine.delayUntilNextBoundaryMs(cues, positionMs = 2_000L, offsetMs = 0L, playbackSpeed = 0f),
        )
        // Clamped to minDelayMs when boundary is 1ms away
        assertEquals(
            16L,
            WebVttCueEngine.delayUntilNextBoundaryMs(cues, positionMs = 3_999L, offsetMs = 0L, playbackSpeed = 1.0f),
        )
        // Clamped to maxDelayMs when no more cues remain
        assertEquals(
            5_000L,
            WebVttCueEngine.delayUntilNextBoundaryMs(cues, positionMs = 10_000L, offsetMs = 0L, maxDelayMs = 5_000L),
        )
    }

    @Test
    fun `boundary scheduling reduces wakeups dramatically compared to 60ms polling`() {
        // Simulate 10 minutes (600s) of movie with 120 subtitle cues (~1 cue every 5s, 2.5s duration)
        val sb = StringBuilder("WEBVTT\n\n")
        for (i in 0 until 120) {
            val startSec = i * 5
            val endSec = startSec + 2
            val sh = startSec / 3600
            val sm = (startSec % 3600) / 60
            val ss = startSec % 60
            val eh = endSec / 3600
            val em = (endSec % 3600) / 60
            val es = endSec % 60
            sb.append(
                String.format(
                    java.util.Locale.US,
                    "%02d:%02d:%02d.000 --> %02d:%02d:%02d.500\nDialogue line %d\n\n",
                    sh, sm, ss, eh, em, es, i,
                ),
            )
        }
        val cues = parseSample(sb.toString())
        assertEquals(120, cues.size)

        var posMs = 0L
        var wakeups = 0
        var transitionsObserved = 0
        var prevActive = WebVttCueEngine.findActiveCues(cues, posMs, 0L)
        while (posMs < 600_000L) {
            val waitMs = WebVttCueEngine.delayUntilNextBoundaryMs(
                cues = cues,
                positionMs = posMs,
                offsetMs = 0L,
                playbackSpeed = 1.0f,
                maxDelayMs = 5_000L,
            )
            posMs += waitMs
            wakeups++
            val active = WebVttCueEngine.findActiveCues(cues, posMs, 0L)
            if (active != prevActive) {
                transitionsObserved++
                prevActive = active
            }
        }

        val pollingWakeups = 600_000 / 60 // 10,000 wakeups with old 60ms loop
        assertTrue("Expected < 400 wakeups, got $wakeups (vs $pollingWakeups polling)", wakeups < 400)
        // All 120 cues appear and clear (239 transitions after initial cue at t=0)
        assertTrue("Expected >= 235 subtitle transitions, got $transitionsObserved", transitionsObserved >= 235)
    }
}
