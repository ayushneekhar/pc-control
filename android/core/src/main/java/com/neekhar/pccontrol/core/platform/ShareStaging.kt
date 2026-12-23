package com.neekhar.pccontrol.core.platform

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.UUID

/**
 * Pure helpers for share-intent filename / MIME resolution and replay deduplication.
 * No Android framework types, so JVM unit tests cover them directly.
 */
object ShareFiles {
  const val OCTET_STREAM = "application/octet-stream"
  private const val MAX_NAME_CHARS = 120

  private val EXTENSION_MIME = mapOf(
    "zip" to "application/zip",
    "gz" to "application/gzip",
    "tgz" to "application/gzip",
    "tar" to "application/x-tar",
    "7z" to "application/x-7z-compressed",
    "rar" to "application/vnd.rar",
    "pdf" to "application/pdf",
    "json" to "application/json",
    "xml" to "application/xml",
    "sql" to "application/sql",
    "txt" to "text/plain",
    "log" to "text/plain",
    "md" to "text/markdown",
    "csv" to "text/csv",
    "html" to "text/html",
    "htm" to "text/html",
    "kt" to "text/plain",
    "py" to "text/x-python",
    "js" to "text/javascript",
    "ts" to "text/plain",
    "sh" to "text/x-shellscript",
    "yaml" to "application/yaml",
    "yml" to "application/yaml",
    "jpg" to "image/jpeg",
    "jpeg" to "image/jpeg",
    "png" to "image/png",
    "gif" to "image/gif",
    "webp" to "image/webp",
    "heic" to "image/heic",
    "heif" to "image/heif",
    "svg" to "image/svg+xml",
    "mp4" to "video/mp4",
    "mkv" to "video/x-matroska",
    "webm" to "video/webm",
    "mov" to "video/quicktime",
    "3gp" to "video/3gpp",
    "mp3" to "audio/mpeg",
    "m4a" to "audio/mp4",
    "aac" to "audio/aac",
    "ogg" to "audio/ogg",
    "opus" to "audio/opus",
    "wav" to "audio/wav",
    "flac" to "audio/flac",
    "apk" to "application/vnd.android.package-archive",
    "doc" to "application/msword",
    "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "xls" to "application/vnd.ms-excel",
    "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    "ppt" to "application/vnd.ms-powerpoint",
    "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
  )

  private val MIME_EXTENSION = mapOf(
    "image/jpeg" to "jpg",
    "image/png" to "png",
    "image/gif" to "gif",
    "image/webp" to "webp",
    "image/heic" to "heic",
    "video/mp4" to "mp4",
    "video/webm" to "webm",
    "video/quicktime" to "mov",
    "audio/mpeg" to "mp3",
    "audio/mp4" to "m4a",
    "audio/ogg" to "ogg",
    "audio/wav" to "wav",
    "application/pdf" to "pdf",
    "application/zip" to "zip",
    "application/json" to "json",
    "text/plain" to "txt",
    "text/csv" to "csv",
    "text/html" to "html",
  )

  /** True when [mime] is a concrete type: not blank and not a wildcard such as "image/any" or "any/any". */
  fun isConcreteMime(mime: String?): Boolean {
    val m = mime?.trim().orEmpty()
    if (m.isEmpty() || !m.contains('/')) return false
    return !m.endsWith("/*") && m != "*/*"
  }

  fun mimeFromFileName(name: String?): String? {
    val ext = name?.substringAfterLast('.', missingDelimiterValue = "")?.lowercase(Locale.ROOT)
    if (ext.isNullOrEmpty()) return null
    return EXTENSION_MIME[ext]
  }

  /**
   * Picks the best MIME type: ContentResolver type, then the filename extension, then the intent's
   * declared type if it is concrete, and finally `application/octet-stream`.
   */
  fun resolveMime(resolverType: String?, intentType: String?, fileName: String?): String {
    resolverType?.trim()?.lowercase(Locale.ROOT)?.takeIf { isConcreteMime(it) && it != OCTET_STREAM }?.let { return it }
    mimeFromFileName(fileName)?.let { return it }
    intentType?.trim()?.lowercase(Locale.ROOT)?.takeIf { isConcreteMime(it) }?.let { return it }
    return OCTET_STREAM
  }

  /**
   * Produces a filesystem-safe display name. Strips path segments and control/reserved characters,
   * caps the length while keeping the extension, and synthesizes `shared-<n>.<ext>` when missing.
   * Adds an extension derived from [mime] when the name has none.
   */
  fun sanitizeFileName(raw: String?, mime: String?, index: Int = 0): String {
    val base = raw
      ?.substringAfterLast('/')
      ?.substringAfterLast('\\')
      ?.replace(Regex("[\\u0000-\\u001F\\u007F:*?\"<>|]"), "_")
      ?.trim()
      ?.trim('.')
      ?.takeIf { it.isNotEmpty() }
    val ext = mime?.trim()?.lowercase(Locale.ROOT)?.let { MIME_EXTENSION[it] }
    val prefix = if (mime?.startsWith("image/", ignoreCase = true) == true) "shared-image" else "shared-file"
    var name = base ?: buildString {
      append(prefix)
      if (index > 0) append('-').append(index + 1)
      if (ext != null) append('.').append(ext)
    }
    if (base != null && !name.contains('.') && ext != null) name = "$name.$ext"
    if (name.length > MAX_NAME_CHARS) {
      val dot = name.lastIndexOf('.')
      val tail = if (dot > 0 && name.length - dot <= 10) name.substring(dot) else ""
      name = name.take(MAX_NAME_CHARS - tail.length) + tail
    }
    return name
  }

  /** Returns [name] or `name (2).ext`, `name (3).ext`, ... so it doesn't collide with [taken]. */
  fun uniqueName(name: String, taken: Set<String>): String {
    if (name !in taken) return name
    val dot = name.lastIndexOf('.')
    val stem = if (dot > 0) name.substring(0, dot) else name
    val ext = if (dot > 0) name.substring(dot) else ""
    var n = 2
    while ("$stem ($n)$ext" in taken) n++
    return "$stem ($n)$ext"
  }

  /**
   * Builds the Chat composer draft from the existing draft plus shared subject / text. The subject is
   * kept only when it adds information (not blank, not already contained in the text).
   */
  fun composeDraft(existing: String?, subject: String?, incoming: String?): String {
    val ex = existing?.trim().orEmpty()
    val body = incoming?.trim().orEmpty()
    val subj = subject?.trim().orEmpty().takeIf { it.isNotEmpty() && !body.contains(it) }
    val shared = listOfNotNull(subj, body.takeIf { it.isNotEmpty() }).joinToString("\n")
    return when {
      ex.isEmpty() -> shared
      shared.isEmpty() -> ex
      ex.contains(shared) -> ex
      else -> "$ex\n$shared"
    }
  }

  /** Composer error text for files dropped while staging, or null when nothing was skipped. */
  fun skippedNotice(oversized: List<String>, failed: List<String>, limitMb: Int): String? {
    val parts = mutableListOf<String>()
    if (oversized.isNotEmpty()) parts += "${describe(oversized)} over the $limitMb MB limit"
    if (failed.isNotEmpty()) parts += "couldn't read ${describe(failed)}"
    if (parts.isEmpty()) return null
    return "Skipped shared " + parts.joinToString("; ") + "."
  }

  private fun describe(names: List<String>): String =
    if (names.size == 1) names.first() else "${names.size} files"

  /** Stable fingerprint of a share intent's content, used to suppress replays after restore. */
  fun fingerprint(
    action: String?,
    type: String?,
    text: String?,
    subject: String?,
    uris: List<String>,
  ): String = listOf(action.orEmpty(), type.orEmpty(), text.orEmpty(), subject.orEmpty(), uris.joinToString("|"))
    .joinToString("\u0001")
    .hashCode()
    .toString(16)

  /**
   * Decides whether a share intent should be imported:
   * - Never when the task was relaunched from Recents (Android replays the original share intent).
   * - Not when the activity is being restored and the fingerprint matches the one already handled.
   */
  fun shouldImport(
    fingerprint: String,
    lastHandledFingerprint: String?,
    isRestoring: Boolean,
    launchedFromHistory: Boolean,
  ): Boolean {
    if (launchedFromHistory) return false
    if (isRestoring && fingerprint == lastHandledFingerprint) return false
    return true
  }
}

/** Result of copying shared URIs into app cache. */
data class StagedShare(
  val payload: SharePayload,
  /** Display names of files skipped for exceeding the size limit. */
  val oversized: List<String> = emptyList(),
  /** Display names of files that could not be read (revoked grant, provider error). */
  val failed: List<String> = emptyList(),
)

/**
 * Copies shared content URIs into `cacheDir/shared/` right away, while the sender's temporary read
 * grant is still valid. The returned payload's attachments point at `file://` URIs in app cache.
 */
object ShareStager {
  private const val DIR = "shared"
  private const val MAX_AGE_MS = 24L * 60L * 60L * 1000L

  fun stage(context: Context, payload: SharePayload, maxBytes: Long): StagedShare {
    if (payload.attachments.isEmpty()) return StagedShare(payload)
    val limitMb = (maxBytes / (1024L * 1024L)).toInt()
    val root = File(context.cacheDir, DIR)
    pruneOld(root)
    val batchDir = File(root, UUID.randomUUID().toString()).apply { mkdirs() }
    val taken = mutableSetOf<String>()
    val staged = mutableListOf<SharedAttachment>()
    val oversized = mutableListOf<String>()
    val failed = mutableListOf<String>()

    payload.attachments.forEachIndexed { index, att ->
      val name = ShareFiles.uniqueName(ShareFiles.sanitizeFileName(att.displayName, att.mimeType, index), taken)
      taken += name
      if (att.sizeBytes != null && att.sizeBytes > maxBytes) {
        oversized += name
        return@forEachIndexed
      }
      val out = File(batchDir, name)
      try {
        val uri = Uri.parse(att.uriString)
        val input = context.contentResolver.openInputStream(uri) ?: throw IOException("No stream")
        var tooBig = false
        var total = 0L
        input.use { stream ->
          out.outputStream().use { sink ->
            val buf = ByteArray(64 * 1024)
            while (true) {
              val n = stream.read(buf)
              if (n < 0) break
              total += n
              if (total > maxBytes) {
                tooBig = true
                break
              }
              sink.write(buf, 0, n)
            }
          }
        }
        if (tooBig) {
          out.delete()
          oversized += name
        } else {
          staged += att.copy(
            uriString = Uri.fromFile(out).toString(),
            mimeType = ShareFiles.resolveMime(att.mimeType, payload.mimeType, name),
            displayName = name,
            sizeBytes = total,
          )
        }
      } catch (_: Exception) {
        out.delete()
        failed += name
      }
    }
    if (staged.isEmpty()) batchDir.delete()
    val notice = ShareFiles.skippedNotice(oversized, failed, limitMb)
    return StagedShare(payload.copy(attachments = staged, notice = notice), oversized, failed)
  }

  private fun pruneOld(root: File) {
    val cutoff = System.currentTimeMillis() - MAX_AGE_MS
    root.listFiles()?.forEach { dir ->
      if (dir.lastModified() < cutoff) dir.deleteRecursively()
    }
  }
}
