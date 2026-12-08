package com.neekhar.pccontrol.core.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PcMotionMathTest {

    @Test
    fun `isReducedMotionScale treats zero negative and non-finite scales as reduced`() {
        assertTrue(PcMotionMath.isReducedMotionScale(0f))
        assertTrue(PcMotionMath.isReducedMotionScale(-1f))
        assertTrue(PcMotionMath.isReducedMotionScale(Float.NaN))
        assertTrue(PcMotionMath.isReducedMotionScale(Float.POSITIVE_INFINITY))
        assertFalse(PcMotionMath.isReducedMotionScale(0.5f))
        assertFalse(PcMotionMath.isReducedMotionScale(1f))
        assertFalse(PcMotionMath.isReducedMotionScale(2f))
    }

    @Test
    fun `clampPressScale keeps press scale restrained`() {
        assertEquals(0.97f, PcMotionMath.clampPressScale(0.97f), 0.0001f)
        assertEquals(0.92f, PcMotionMath.clampPressScale(0.70f), 0.0001f)
        assertEquals(1.0f, PcMotionMath.clampPressScale(1.25f), 0.0001f)
        assertEquals(0.97f, PcMotionMath.clampPressScale(Float.NaN), 0.0001f)
    }

    @Test
    fun `compareNumericTrend detects up down and neutral changes across units`() {
        assertEquals(1, PcMotionMath.compareNumericTrend("42", "43"))
        assertEquals(-1, PcMotionMath.compareNumericTrend("43", "42"))
        assertEquals(0, PcMotionMath.compareNumericTrend("42", "42"))
        assertEquals(1, PcMotionMath.compareNumericTrend("12.4 GB", "12.9 GB"))
        assertEquals(-1, PcMotionMath.compareNumericTrend("81.2°C", "76.5°C"))
        assertEquals(1, PcMotionMath.compareNumericTrend("142.3 GB free", "158.1 GB free"))
        assertEquals(0, PcMotionMath.compareNumericTrend("–", "42"))
        assertEquals(0, PcMotionMath.compareNumericTrend(null, "42"))
        assertEquals(0, PcMotionMath.compareNumericTrend("Offline", "Online"))
    }

    @Test
    fun `hasNumericContent distinguishes metrics from plain status labels`() {
        assertTrue(PcMotionMath.hasNumericContent("Up 3d 4h"))
        assertTrue(PcMotionMath.hasNumericContent("Checked 14:05"))
        assertFalse(PcMotionMath.hasNumericContent("Offline"))
        assertFalse(PcMotionMath.hasNumericContent(""))
    }
}
