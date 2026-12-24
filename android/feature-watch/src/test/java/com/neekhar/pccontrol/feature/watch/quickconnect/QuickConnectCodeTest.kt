package com.neekhar.pccontrol.feature.watch.quickconnect

import androidx.compose.ui.text.AnnotatedString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickConnectCodeTest {

    @Test
    fun `sanitize strips spaces dashes and punctuation`() {
        assertEquals("123456", QuickConnectCode.sanitize("123 456"))
        assertEquals("123456", QuickConnectCode.sanitize(" 123-456 "))
        assertEquals("123456", QuickConnectCode.sanitize("12\u00a03\n456."))
        assertEquals("AbC123", QuickConnectCode.sanitize("AbC 123"))
        assertEquals("", QuickConnectCode.sanitize("  - "))
    }

    @Test
    fun `sanitize drops non-ascii digits and caps length`() {
        assertEquals("12", QuickConnectCode.sanitize("1\u0663\u00e92"))
        assertEquals(QuickConnectCode.MAX_LEN, QuickConnectCode.sanitize("9".repeat(64)).length)
    }

    @Test
    fun `submittable only when a code remains`() {
        assertTrue(QuickConnectCode.isSubmittable("123456"))
        assertTrue(QuickConnectCode.isSubmittable(" 1 "))
        assertFalse(QuickConnectCode.isSubmittable(""))
        assertFalse(QuickConnectCode.isSubmittable(" - "))
    }

    @Test
    fun `grouping inserts a display space after the third character`() {
        assertEquals("12", QuickConnectCode.grouped("12"))
        assertEquals("123", QuickConnectCode.grouped("123"))
        assertEquals("123 4", QuickConnectCode.grouped("1234"))
        assertEquals("123 456", QuickConnectCode.grouped("123456"))
    }

    @Test
    fun `grouping transformation keeps cursor offsets consistent`() {
        val t = QuickConnectGroupingTransformation.filter(AnnotatedString("123456"))
        assertEquals("123 456", t.text.text)
        val m = t.offsetMapping
        assertEquals(0, m.originalToTransformed(0))
        assertEquals(3, m.originalToTransformed(3))
        assertEquals(5, m.originalToTransformed(4))
        assertEquals(7, m.originalToTransformed(6))
        assertEquals(3, m.transformedToOriginal(3))
        assertEquals(3, m.transformedToOriginal(4))
        assertEquals(6, m.transformedToOriginal(7))
        for (o in 0..6) assertEquals(o, m.transformedToOriginal(m.originalToTransformed(o)))
    }
}
