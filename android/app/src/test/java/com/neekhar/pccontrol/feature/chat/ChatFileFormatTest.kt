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

    @Test
    fun formatDurationUsesClockStyle() {
        assertEquals("", ChatFileFormat.formatDuration(null))
        assertEquals("", ChatFileFormat.formatDuration(0))
        assertEquals("0:01", ChatFileFormat.formatDuration(800))
        assertEquals("0:24", ChatFileFormat.formatDuration(24_400))
        assertEquals("12:05", ChatFileFormat.formatDuration(725_000))
        assertEquals("1:02:09", ChatFileFormat.formatDuration(3_729_000))
    }

    @Test
    fun videoCardSizeKeepsAspectWithinCaps() {
        val (lw, lh) = ChatFileFormat.videoCardSize(1920, 1080)
        assertEquals(260f, lw, 0.01f)
        assertEquals(146.25f, lh, 0.01f)

        // 9:16 Reel is height-capped at 340 dp.
        val (pw, ph) = ChatFileFormat.videoCardSize(1080, 1920)
        assertEquals(340f, ph, 0.01f)
        assertEquals(191.25f, pw, 0.01f)

        // Unknown dimensions fall back to 16:9; extreme ratios are clamped.
        val (uw, uh) = ChatFileFormat.videoCardSize(null, null)
        assertEquals(260f, uw, 0.01f)
        assertEquals(146.25f, uh, 0.01f)
        val (tw, th) = ChatFileFormat.videoCardSize(100, 10_000)
        assertEquals(340f, th, 0.01f)
        assertEquals(340f * 9f / 21f, tw, 0.01f)
    }

    @Test
    fun isVideoMatchesKindMimeOrExtension() {
        assertTrue(ChatFileFormat.isVideo("video", "", "clip"))
        assertTrue(ChatFileFormat.isVideo("file", "video/webm", "clip"))
        assertTrue(ChatFileFormat.isVideo("file", "application/octet-stream", "clip.MKV"))
        assertFalse(ChatFileFormat.isVideo("file", "application/pdf", "report.pdf"))
    }

    @Test
    fun attachmentDecodesVideoMetadata() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val att = json.decodeFromString(
            ChatAttachment.serializer(),
            """{"id":"0123456789abcdef","name":"reel.mp4","mime_type":"video/mp4","size_bytes":1234,
               "kind":"video","url":"/pc/api/chat/file/0123456789abcdef",
               "poster_url":"/pc/api/chat/file/0123456789abcdef/poster","duration_ms":24000,
               "width":1080,"height":1920}""",
        )
        assertTrue(att.isVideo)
        assertFalse(att.isImage)
        assertEquals(24_000L, att.durationMs)
        assertEquals(1080, att.width)
        assertEquals(1920, att.height)
        assertEquals("/pc/api/chat/file/0123456789abcdef/poster", att.posterUrl)

        val legacy = json.decodeFromString(
            ChatAttachment.serializer(),
            """{"id":"a","name":"doc.pdf","mime_type":"application/pdf","kind":"file","url":"/x"}""",
        )
        assertFalse(legacy.isVideo)
        assertEquals(null, legacy.posterUrl)
    }

    @Test
    fun downloadProgressCalculatesDeterminateAndIndeterminateStates() {
        val indeterminate = ChatDownloadProgress(bytesDownloaded = 2048L, totalBytes = 0L)
        assertEquals(null, indeterminate.fraction)
        assertEquals(null, indeterminate.percent)
        assertEquals("…", indeterminate.compactLabel())
        assertEquals("Downloading · 2.0 KB", indeterminate.subtitleLabel())

        val half = ChatDownloadProgress(bytesDownloaded = 500L, totalBytes = 1000L)
        assertEquals(0.5f, half.fraction!!, 0.001f)
        assertEquals(50, half.percent)
        assertEquals("50%", half.compactLabel())
        assertEquals("Downloading · 50%", half.subtitleLabel())

        val saving = ChatDownloadProgress(bytesDownloaded = 1000L, totalBytes = 1000L, savingToDevice = true)
        assertEquals(null, saving.fraction)
        assertEquals(null, saving.percent)
        assertEquals("Saving", saving.compactLabel())
        assertEquals("Saving…", saving.subtitleLabel())
    }

    @Test
    fun downloadNotifierFormatsBytesCleanly() {
        assertEquals("512 B", com.neekhar.pccontrol.core.platform.ChatDownloadNotifier.formatDownloadBytes(512L))
        assertEquals("48 KB", com.neekhar.pccontrol.core.platform.ChatDownloadNotifier.formatDownloadBytes(48L * 1024L))
        assertEquals("12.5 MB", com.neekhar.pccontrol.core.platform.ChatDownloadNotifier.formatDownloadBytes((12.5 * 1024 * 1024).toLong()))
    }
}
