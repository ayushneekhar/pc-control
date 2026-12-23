package com.neekhar.pccontrol.core.platform

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareFilesTest {

  @Test
  fun resolveMime_prefersConcreteResolverType() {
    assertEquals("application/pdf", ShareFiles.resolveMime("application/pdf", "*/*", "doc.bin"))
    assertEquals("image/png", ShareFiles.resolveMime("IMAGE/PNG", null, null))
  }

  @Test
  fun resolveMime_fallsBackToExtensionWhenResolverIsMissingOrGeneric() {
    assertEquals("application/zip", ShareFiles.resolveMime(null, "*/*", "backup.ZIP"))
    assertEquals("application/sql", ShareFiles.resolveMime("application/octet-stream", "*/*", "dump.sql"))
    assertEquals("video/mp4", ShareFiles.resolveMime(null, "video/*", "clip.mp4"))
    assertEquals("text/plain", ShareFiles.resolveMime("", null, "notes.txt"))
  }

  @Test
  fun resolveMime_usesConcreteIntentTypeThenOctetStream() {
    assertEquals("audio/mpeg", ShareFiles.resolveMime(null, "audio/mpeg", "track"))
    assertEquals(ShareFiles.OCTET_STREAM, ShareFiles.resolveMime(null, "image/*", "photo"))
    assertEquals(ShareFiles.OCTET_STREAM, ShareFiles.resolveMime(null, "*/*", null))
    assertEquals(ShareFiles.OCTET_STREAM, ShareFiles.resolveMime(null, null, "archive.unknownext"))
  }

  @Test
  fun isConcreteMime_rejectsWildcardsAndBlank() {
    assertTrue(ShareFiles.isConcreteMime("text/plain"))
    assertFalse(ShareFiles.isConcreteMime("*/*"))
    assertFalse(ShareFiles.isConcreteMime("image/*"))
    assertFalse(ShareFiles.isConcreteMime(""))
    assertFalse(ShareFiles.isConcreteMime(null))
    assertFalse(ShareFiles.isConcreteMime("plain"))
  }

  @Test
  fun sanitizeFileName_keepsNormalNames() {
    assertEquals("report.pdf", ShareFiles.sanitizeFileName("report.pdf", "application/pdf"))
    assertEquals("my backup.zip", ShareFiles.sanitizeFileName("  my backup.zip ", "application/zip"))
  }

  @Test
  fun sanitizeFileName_stripsPathsAndReservedCharacters() {
    assertEquals("passwd", ShareFiles.sanitizeFileName("../../etc/passwd", null))
    assertEquals("evil.txt", ShareFiles.sanitizeFileName("C:\\Users\\x\\evil.txt", "text/plain"))
    assertEquals("a_b_c.txt", ShareFiles.sanitizeFileName("a:b|c.txt", "text/plain"))
  }

  @Test
  fun sanitizeFileName_synthesizesNameAndExtensionWhenMissing() {
    assertEquals("shared-image.jpg", ShareFiles.sanitizeFileName(null, "image/jpeg"))
    assertEquals("shared-image-3.png", ShareFiles.sanitizeFileName("", "image/png", index = 2))
    assertEquals("shared-file", ShareFiles.sanitizeFileName("...", ShareFiles.OCTET_STREAM))
    assertEquals("IMG_1234.jpg", ShareFiles.sanitizeFileName("IMG_1234", "image/jpeg"))
    assertEquals("1000012345", ShareFiles.sanitizeFileName("1000012345", "application/x-unknown"))
  }

  @Test
  fun sanitizeFileName_capsLengthButKeepsExtension() {
    val long = "a".repeat(300) + ".mp4"
    val name = ShareFiles.sanitizeFileName(long, "video/mp4")
    assertEquals(120, name.length)
    assertTrue(name.endsWith(".mp4"))
  }

  @Test
  fun uniqueName_appendsCounterOnCollision() {
    assertEquals("a.txt", ShareFiles.uniqueName("a.txt", emptySet()))
    assertEquals("a (2).txt", ShareFiles.uniqueName("a.txt", setOf("a.txt")))
    assertEquals("a (3).txt", ShareFiles.uniqueName("a.txt", setOf("a.txt", "a (2).txt")))
    assertEquals("README (2)", ShareFiles.uniqueName("README", setOf("README")))
  }

  @Test
  fun composeDraft_prefillsAndAppends() {
    assertEquals("https://x.com/a", ShareFiles.composeDraft("", null, "https://x.com/a"))
    assertEquals("hello\nhttps://x.com/a", ShareFiles.composeDraft("hello", null, "https://x.com/a"))
    assertEquals("hello", ShareFiles.composeDraft("  hello  ", null, null))
    assertEquals("", ShareFiles.composeDraft(null, " ", " "))
  }

  @Test
  fun composeDraft_includesSubjectOnlyWhenItAddsInformation() {
    assertEquals(
      "Cool article\nhttps://x.com/a",
      ShareFiles.composeDraft(null, "Cool article", "https://x.com/a"),
    )
    assertEquals(
      "Cool article https://x.com/a",
      ShareFiles.composeDraft(null, "Cool article", "Cool article https://x.com/a"),
    )
    assertEquals("Photo caption", ShareFiles.composeDraft(null, "Photo caption", null))
  }

  @Test
  fun composeDraft_doesNotDuplicateTextAlreadyInDraft() {
    assertEquals("see https://x.com/a", ShareFiles.composeDraft("see https://x.com/a", null, "https://x.com/a"))
  }

  @Test
  fun fingerprint_isStableAndContentSensitive() {
    val a = ShareFiles.fingerprint("SEND", "*/*", "hi", null, listOf("content://a/1"))
    val b = ShareFiles.fingerprint("SEND", "*/*", "hi", null, listOf("content://a/1"))
    val c = ShareFiles.fingerprint("SEND", "*/*", "hi", null, listOf("content://a/2"))
    val d = ShareFiles.fingerprint("SEND_MULTIPLE", "*/*", "hi", null, listOf("content://a/1"))
    assertEquals(a, b)
    assertNotEquals(a, c)
    assertNotEquals(a, d)
  }

  @Test
  fun shouldImport_suppressesReplays() {
    // Fresh share on cold start or onNewIntent.
    assertTrue(ShareFiles.shouldImport("f1", null, isRestoring = false, launchedFromHistory = false))
    // Same content shared again intentionally while running is still imported.
    assertTrue(ShareFiles.shouldImport("f1", "f1", isRestoring = false, launchedFromHistory = false))
    // Activity recreated / restored after process death with the original intent.
    assertFalse(ShareFiles.shouldImport("f1", "f1", isRestoring = true, launchedFromHistory = false))
    // Restored, but with a different share than the one handled.
    assertTrue(ShareFiles.shouldImport("f2", "f1", isRestoring = true, launchedFromHistory = false))
    // Relaunched from Recents: Android replays the original share intent.
    assertFalse(ShareFiles.shouldImport("f1", null, isRestoring = false, launchedFromHistory = true))
  }

  @Test
  fun skippedNotice_describesOversizedAndUnreadableFiles() {
    assertNull(ShareFiles.skippedNotice(emptyList(), emptyList(), 15))
    assertEquals(
      "Skipped shared movie.mp4 over the 15 MB limit.",
      ShareFiles.skippedNotice(listOf("movie.mp4"), emptyList(), 15),
    )
    assertEquals(
      "Skipped shared 2 files over the 15 MB limit; couldn't read a.zip.",
      ShareFiles.skippedNotice(listOf("x", "y"), listOf("a.zip"), 15),
    )
  }

  @Test
  fun sharePayload_withOnlyNoticeIsNotEmptyAndRoutesToChat() {
    val payload = SharePayload(notice = "Skipped shared a.zip over the 15 MB limit.")
    assertFalse(payload.isEmpty)
    assertEquals(ShareDestination.CHAT, payload.suggestedDestination)
  }

  @Test
  fun parseRawShare_multipleFilesWithCaptionRouteToChat() {
    val payload = ShareIntentParser.parseRawShare(
      action = ShareIntentParser.ACTION_SEND_MULTIPLE,
      mimeType = "*/*",
      text = "Logs from today https://youtu.be/dQw4w9WgXcQ",
      subject = "Bug report",
      attachments = listOf(
        SharedAttachment("content://p/1", "application/zip", "logs.zip"),
        SharedAttachment("content://p/2", "application/pdf", "spec.pdf"),
        SharedAttachment("content://p/1", "application/zip", "logs.zip"),
      ),
    )!!
    assertEquals(2, payload.attachments.size)
    assertEquals("Bug report", payload.subject)
    // Attachments win over the YouTube link so the files land in Chat.
    assertEquals(ShareDestination.CHAT, payload.suggestedDestination)
    assertTrue(payload.hasFiles)
  }
}
