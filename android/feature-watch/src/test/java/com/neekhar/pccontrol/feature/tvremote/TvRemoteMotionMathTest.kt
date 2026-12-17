package com.neekhar.pccontrol.feature.tvremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TvRemoteMotionMathTest {

    @Test
    fun `equalizerBarFraction settles when paused and stays static under reduced motion`() {
        // Paused bars ignore phase and settle to calm low resting fractions
        assertEquals(
            TvRemoteMotionMath.equalizerBarFraction(0, isPlaying = false, reducedMotion = false, phase = 0f),
            TvRemoteMotionMath.equalizerBarFraction(0, isPlaying = false, reducedMotion = false, phase = 1f),
            0.0001f,
        )
        assertTrue(TvRemoteMotionMath.equalizerBarFraction(1, isPlaying = false, reducedMotion = false, phase = 1f) < 0.55f)

        // Reduced motion playing stays static regardless of phase
        val rmLow = TvRemoteMotionMath.equalizerBarFraction(1, isPlaying = true, reducedMotion = true, phase = 0f)
        val rmHigh = TvRemoteMotionMath.equalizerBarFraction(1, isPlaying = true, reducedMotion = true, phase = 1f)
        assertEquals(rmLow, rmHigh, 0.0001f)
        assertTrue(rmHigh > 0.7f)

        // Active playing varies smoothly across phase
        val low = TvRemoteMotionMath.equalizerBarFraction(1, isPlaying = true, reducedMotion = false, phase = 0f)
        val high = TvRemoteMotionMath.equalizerBarFraction(1, isPlaying = true, reducedMotion = false, phase = 1f)
        assertTrue(high > low)
        assertEquals(1.0f, high, 0.0001f)
    }

    @Test
    fun `dpadPressNudgeDp nudges along pressed direction and zeroes under reduced motion`() {
        assertEquals(0f to -1.8f, TvRemoteMotionMath.dpadPressNudgeDp("DPAD_UP", pressed = true, reducedMotion = false))
        assertEquals(0f to 1.8f, TvRemoteMotionMath.dpadPressNudgeDp("DPAD_DOWN", pressed = true, reducedMotion = false))
        assertEquals(-1.8f to 0f, TvRemoteMotionMath.dpadPressNudgeDp("DPAD_LEFT", pressed = true, reducedMotion = false))
        assertEquals(1.8f to 0f, TvRemoteMotionMath.dpadPressNudgeDp("DPAD_RIGHT", pressed = true, reducedMotion = false))

        assertEquals(0f to 0f, TvRemoteMotionMath.dpadPressNudgeDp("DPAD_UP", pressed = false, reducedMotion = false))
        assertEquals(0f to 0f, TvRemoteMotionMath.dpadPressNudgeDp("DPAD_UP", pressed = true, reducedMotion = true))
        assertEquals(0f to 0f, TvRemoteMotionMath.dpadPressNudgeDp("DPAD_CENTER", pressed = true, reducedMotion = false))
    }

    @Test
    fun `radialPressEnvelope expands radius and alpha cleanly within bounds`() {
        assertEquals(0f to 0f, TvRemoteMotionMath.radialPressEnvelope(0f))
        assertEquals(0f to 0f, TvRemoteMotionMath.radialPressEnvelope(Float.NaN))

        val (midRadius, midAlpha) = TvRemoteMotionMath.radialPressEnvelope(0.5f, maxAlpha = 0.24f)
        assertEquals(0.66f, midRadius, 0.001f)
        assertEquals(0.12f, midAlpha, 0.001f)

        val (fullRadius, fullAlpha) = TvRemoteMotionMath.radialPressEnvelope(1.5f, maxAlpha = 0.24f)
        assertEquals(1.0f, fullRadius, 0.001f)
        assertEquals(0.24f, fullAlpha, 0.001f)
    }
}
