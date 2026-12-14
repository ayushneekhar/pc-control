package com.neekhar.pccontrol.feature.chat

import java.util.Locale

/** Which glyph a non-image attachment card shows. */
enum class ChatFileIconKind { PDF, ARCHIVE, CODE, DOCUMENT }

/**
 * Pure helpers for non-image chat attachments (labels, MIME resolution, cache naming).
 * Kept free of Android APIs so they run under plain JVM unit tests.
 */
object ChatFileFormat {
    const val GENERIC_MIME = "application/octet-stream"

    private val extRe = Regex("^[A-Za-z0-9]{1,6}$")

    private val mimeLabels = mapOf(
        "application/pdf" to "PDF",
        "application/zip" to "ZIP",
        "application/x-zip-compressed" to "ZIP",
        "application/gzip" to "GZ",
        "application/x-tar" to "TAR",
        "application/x-7z-compressed" to "7Z",
        "application/json" to "JSON",
        "application/msword" to "DOC",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document" to "DOCX",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" to "XLSX",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation" to "PPTX",
        "text/plain" to "TXT",
        "text/csv" to "CSV",
        "text/markdown" to "MD",
        "text/x-tex" to "TEX",
    )

    /** Fallback MIME types for extensions Android's MimeTypeMap tends to miss. */
    private val extMimes = mapOf(
        "tex" to "text/x-tex",
        "md" to "text/markdown",
        "log" to "text/plain",
        "kt" to "text/plain",
        "py" to "text/plain",
        "sh" to "text/plain",
        "yml" to "text/plain",
        "yaml" to "text/plain",
        "toml" to "text/plain",
    )

    private val archiveExts = setOf("zip", "gz", "tgz", "tar", "7z", "rar", "xz", "bz2", "zst", "apk")
    private val codeExts = setOf(
        "tex", "json", "xml", "yml", "yaml", "toml", "kt", "kts", "java", "py", "js", "ts", "tsx",
        "sh", "c", "h", "cpp", "rs", "go", "html", "css", "sql", "gradle",
    )

    /** Lower-case extension of [name] without the dot, or "" when there isn't a sensible one. */
    fun extensionOf(name: String): String {
        val base = name.substringAfterLast('/').trim()
        val dot = base.lastIndexOf('.')
        if (dot <= 0 || dot == base.length - 1) return ""
        val ext = base.substring(dot + 1)
        return if (extRe.matches(ext)) ext.lowercase(Locale.US) else ""
    }

    private fun normalizeMime(mime: String): String =
        mime.substringBefore(';').trim().lowercase(Locale.US)

    /** Short upper-case type label, e.g. "PDF", "TEX", "ZIP"; "FILE" when unknown. */
    fun typeLabel(name: String, mime: String): String {
        val ext = extensionOf(name)
        if (ext.isNotEmpty()) return ext.uppercase(Locale.US)
        return mimeLabels[normalizeMime(mime)] ?: "FILE"
    }

    /** Card subtitle such as "PDF · 36 KB". Size is omitted when unknown. */
    fun metaLine(name: String, mime: String, sizeBytes: Long): String {
        val label = typeLabel(name, mime)
        return if (sizeBytes > 0L) "$label · ${ChatLogic.formatAttachmentSize(sizeBytes)}" else label
    }

    fun iconKind(name: String, mime: String): ChatFileIconKind {
        val ext = extensionOf(name)
        val mt = normalizeMime(mime)
        return when {
            ext == "pdf" || mt == "application/pdf" -> ChatFileIconKind.PDF
            ext in archiveExts || mt.contains("zip") || mt.contains("compressed") || mt == "application/x-tar" ->
                ChatFileIconKind.ARCHIVE
            ext in codeExts -> ChatFileIconKind.CODE
            else -> ChatFileIconKind.DOCUMENT
        }
    }

    /**
     * MIME to hand to `ACTION_VIEW`. Uses the server's type unless it is blank or generic, then
     * falls back to [platformLookup] (MimeTypeMap) and a small built-in table.
     */
    fun resolveViewMime(mime: String, name: String, platformLookup: (String) -> String? = { null }): String {
        val mt = normalizeMime(mime)
        if (mt.isNotEmpty() && mt != GENERIC_MIME && mt.contains('/')) return mt
        val ext = extensionOf(name)
        if (ext.isNotEmpty()) {
            platformLookup(ext)?.let { found ->
                val n = normalizeMime(found)
                if (n.contains('/')) return n
            }
            extMimes[ext]?.let { return it }
        }
        return GENERIC_MIME
    }

    /** Filesystem-safe display name for the local cache / Downloads entry. */
    fun safeFileName(name: String): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        val cleaned = buildString {
            for (ch in base) {
                append(if (ch.isISOControl() || ch in "/\\:*?\"<>|") '_' else ch)
            }
        }.trim().trimStart('.')
        return cleaned.take(120).ifBlank { "attachment" }
    }

    /** Relative cache path `chat-files/<id>/<name>` so names never collide across messages. */
    fun cacheRelativePath(attachmentId: String, name: String): String {
        val safeId = attachmentId.filter { it.isLetterOrDigit() }.ifBlank { "unknown" }
        return "$CACHE_DIR/$safeId/${safeFileName(name)}"
    }

    /** A cached copy is reusable when it is non-empty and matches the expected size (if known). */
    fun isCachedCopyValid(cachedLength: Long, expectedSize: Long): Boolean =
        cachedLength > 0L && (expectedSize <= 0L || cachedLength == expectedSize)

    const val CACHE_DIR = "chat-files"
}
