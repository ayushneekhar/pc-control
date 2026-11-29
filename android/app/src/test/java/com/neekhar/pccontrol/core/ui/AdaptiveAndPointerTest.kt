package com.neekhar.pccontrol.core.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveAndPointerTest {

    @Test
    fun `classifyWidth maps Material 3 breakpoints cleanly`() {
        assertEquals(PcWidthClass.Compact, AdaptiveLayoutMetrics.classifyWidth(360))
        assertEquals(PcWidthClass.Compact, AdaptiveLayoutMetrics.classifyWidth(599))
        assertEquals(PcWidthClass.Medium, AdaptiveLayoutMetrics.classifyWidth(600))
        assertEquals(PcWidthClass.Medium, AdaptiveLayoutMetrics.classifyWidth(839))
        assertEquals(PcWidthClass.Expanded, AdaptiveLayoutMetrics.classifyWidth(840))
        assertEquals(PcWidthClass.Expanded, AdaptiveLayoutMetrics.classifyWidth(1920))
    }

    @Test
    fun `navigation rail and two-pane flags preserve compact phones`() {
        assertFalse(AdaptiveLayoutMetrics.useNavigationRail(PcWidthClass.Compact))
        assertTrue(AdaptiveLayoutMetrics.useNavigationRail(PcWidthClass.Medium))
        assertTrue(AdaptiveLayoutMetrics.useNavigationRail(PcWidthClass.Expanded))

        assertFalse(AdaptiveLayoutMetrics.useTwoPane(PcWidthClass.Compact, 412))
        assertFalse(AdaptiveLayoutMetrics.useTwoPane(PcWidthClass.Medium, 720))
        assertFalse(AdaptiveLayoutMetrics.useTwoPane(PcWidthClass.Expanded, 800))
        assertTrue(AdaptiveLayoutMetrics.useTwoPane(PcWidthClass.Expanded, 840))
        assertTrue(AdaptiveLayoutMetrics.useTwoPane(PcWidthClass.Expanded, 1280))
    }

    @Test
    fun `posterGridColumns scales from 3 on phones up to 7 on wide DeX monitors`() {
        assertEquals(3, AdaptiveLayoutMetrics.posterGridColumns(360))
        assertEquals(3, AdaptiveLayoutMetrics.posterGridColumns(519))
        assertEquals(4, AdaptiveLayoutMetrics.posterGridColumns(520))
        assertEquals(4, AdaptiveLayoutMetrics.posterGridColumns(699))
        assertEquals(5, AdaptiveLayoutMetrics.posterGridColumns(700))
        assertEquals(6, AdaptiveLayoutMetrics.posterGridColumns(920))
        assertEquals(7, AdaptiveLayoutMetrics.posterGridColumns(1160))
        assertEquals(7, AdaptiveLayoutMetrics.posterGridColumns(1800))
    }

    @Test
    fun `contentMaxWidthDp leaves compact uncapped and caps larger screens`() {
        assertNull(AdaptiveLayoutMetrics.contentMaxWidthDp(PcWidthClass.Compact))
        assertEquals(760, AdaptiveLayoutMetrics.contentMaxWidthDp(PcWidthClass.Medium))
        assertEquals(840, AdaptiveLayoutMetrics.contentMaxWidthDp(PcWidthClass.Medium, wideContent = true))
        assertEquals(920, AdaptiveLayoutMetrics.contentMaxWidthDp(PcWidthClass.Expanded))
        assertEquals(1080, AdaptiveLayoutMetrics.contentMaxWidthDp(PcWidthClass.Expanded, wideContent = true))
    }

    @Test
    fun `centeredHorizontalPaddingDp preserves phone min padding and centers wide windows`() {
        assertEquals(18, AdaptiveLayoutMetrics.centeredHorizontalPaddingDp(390, null, 18))
        assertEquals(18, AdaptiveLayoutMetrics.centeredHorizontalPaddingDp(700, 920, 18))
        assertEquals(180, AdaptiveLayoutMetrics.centeredHorizontalPaddingDp(1280, 920, 18))
        assertEquals(18, AdaptiveLayoutMetrics.centeredHorizontalPaddingDp(930, 920, 18))
    }

    @Test
    fun `listPaneWidthDp clamps cleanly across DeX monitor widths`() {
        assertEquals(300, AdaptiveLayoutMetrics.listPaneWidthDp(700, minDp = 300, maxDp = 400, fraction = 0.36f))
        assertEquals(360, AdaptiveLayoutMetrics.listPaneWidthDp(1000, minDp = 300, maxDp = 400, fraction = 0.36f))
        assertEquals(400, AdaptiveLayoutMetrics.listPaneWidthDp(1800, minDp = 300, maxDp = 400, fraction = 0.36f))
    }

    @Test
    fun `useContextDropdownMenu activates on mouse or large screens`() {
        assertFalse(AdaptiveLayoutMetrics.useContextDropdownMenu(PcWidthClass.Compact, triggeredByMouse = false))
        assertTrue(AdaptiveLayoutMetrics.useContextDropdownMenu(PcWidthClass.Compact, triggeredByMouse = true))
        assertTrue(AdaptiveLayoutMetrics.useContextDropdownMenu(PcWidthClass.Medium, triggeredByMouse = false))
        assertTrue(AdaptiveLayoutMetrics.useContextDropdownMenu(PcWidthClass.Expanded, triggeredByMouse = false))
    }

    @Test
    fun `PointerMath horizontal wheel resolves trackpad X and shift-wheel without trapping vertical scroll`() {
        assertEquals(96f, PointerMath.resolveHorizontalWheelDeltaPx(scrollDeltaX = 1f, scrollDeltaY = 0f, shiftPressed = false), 0.001f)
        assertEquals(-96f, PointerMath.resolveHorizontalWheelDeltaPx(scrollDeltaX = -1f, scrollDeltaY = 0.5f, shiftPressed = false), 0.001f)
        assertEquals(0f, PointerMath.resolveHorizontalWheelDeltaPx(scrollDeltaX = 0f, scrollDeltaY = 1f, shiftPressed = false), 0.001f)
        assertEquals(96f, PointerMath.resolveHorizontalWheelDeltaPx(scrollDeltaX = 0f, scrollDeltaY = 1f, shiftPressed = true), 0.001f)
    }

    @Test
    fun `PointerMath clampAnchorOffsetDp converts pixels safely and guards density`() {
        val (x1, y1) = PointerMath.clampAnchorOffsetDp(pointerPxX = 240f, pointerPxY = 120f, density = 2f)
        assertEquals(120f, x1, 0.001f)
        assertEquals(60f, y1, 0.001f)

        val (x2, y2) = PointerMath.clampAnchorOffsetDp(pointerPxX = -10f, pointerPxY = -5f, density = 0f)
        assertEquals(0f, x2, 0.001f)
        assertEquals(0f, y2, 0.001f)
    }
}
