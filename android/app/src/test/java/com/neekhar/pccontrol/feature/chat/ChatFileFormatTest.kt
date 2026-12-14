package com.neekhar.pccontrol.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatFileFormatTest {

    @Test
    fun metaLineShowsTypeAndSize() {
        assertEquals("PDF · 36 KB", ChatFileFormat.metaLine("report.pdf", "application/pdf", 36L * 1024))
        assertEquals("TEX · 812 B", ChatFileFormat.metaLine("paper.tex", "text/x-tex", 812))
        assertEquals("ZIP · 2.5 MB", ChatFileFormat.metaLine("bundle.zip", "application/zip", 2_621_440))
        assertEquals("PDF", ChatFileFormat.metaLine("report.pdf", "application/pdf", 0))
    }

    @Test
    fun typeLabelFallsBackToMimeThenFile() {
        assertEquals("PDF", ChatFileFormat.typeLabel("report", "application/pdf"))
        assertEquals("FILE", ChatFileFormat.typeLabel("blob", "application/octet-stream"))
        assertEquals("FILE", ChatFileFormat.typeLabel(".bashrc", ""))
        assertEquals("FILE", ChatFileFormat.typeLabel("weird.toolongext", ""))
        assertEquals("GZ", ChatFileFormat.typeLabel("logs.tar.gz", "application/gzip"))
    }

    @Test
    fun iconKindPicksGlyph() {
        assertEquals(ChatFileIconKind.PDF, ChatFileFormat.iconKind("a.pdf", ""))
        assertEquals(ChatFileIconKind.ARCHIVE, ChatFileFormat.iconKind("a.zip", "application/zip"))
        assertEquals(ChatFileIconKind.CODE, ChatFileFormat.iconKind("paper.tex", "text/x-tex"))
        assertEquals(ChatFileIconKind.DOCUMENT, ChatFileFormat.iconKind("notes.txt", "text/plain"))
    }

    @Test
    fun resolveViewMimePrefersServerTypeThenLookups() {
        assertEquals("application/pdf", ChatFileFormat.resolveViewMime("application/pdf; charset=binary", "x.pdf"))
        assertEquals(
            "application/pdf",
            ChatFileFormat.resolveViewMime("application/octet-stream", "x.pdf") { if (it == "pdf") "application/pdf" else null },
        )
        assertEquals("text/x-tex", ChatFileFormat.resolveViewMime("", "paper.tex"))
        assertEquals(ChatFileFormat.GENERIC_MIME, ChatFileFormat.resolveViewMime("", "noext"))
    }

    @Test
    fun cachePathIsSafeAndScopedById() {
        assertEquals("chat-files/abc123/report.pdf", ChatFileFormat.cacheRelativePath("abc123", "report.pdf"))
        assertEquals("chat-files/abc/a_b_c.txt", ChatFileFormat.cacheRelativePath("a/b/c", "a:b?c.txt"))
        assertEquals("chat-files/unknown/attachment", ChatFileFormat.cacheRelativePath("../", "..."))
        assertEquals("passwd", ChatFileFormat.safeFileName("../../etc/passwd"))
    }

    @Test
    fun cachedCopyValidity() {
        assertTrue(ChatFileFormat.isCachedCopyValid(100, 100))
        assertTrue(ChatFileFormat.isCachedCopyValid(100, 0))
        assertFalse(ChatFileFormat.isCachedCopyValid(50, 100))
        assertFalse(ChatFileFormat.isCachedCopyValid(0, 0))
    }
}
