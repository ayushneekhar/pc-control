package com.neekhar.pccontrol.feature.watch.downloads

import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale
import kotlin.math.roundToInt

@Serializable
enum class OfflineDownloadStatus {
    QUEUED,
    DOWNLOADING,
    PAUSED,
    COMPLETED,
    FAILED,
}

enum class WatchDownloadProfile(
    val wire: String,
    val label: String,
    val subtitle: String,
) {
    P1080("1080p", "1080p Smaller", "NVENC · ~1.5–3 GB/hr"),
    P720("720p", "720p Compact", "NVENC · ~0.7–1.4 GB/hr"),
    ORIGINAL("original", "Original", "Full source quality");

    companion object {
        fun fromWire(raw: String?): WatchDownloadProfile = when (raw?.trim()?.lowercase(Locale.US)) {
            "1080p" -> P1080
            "720p" -> P720
            else -> ORIGINAL
        }
    }
}

@Serializable
data class WatchDownloadProfileOption(
    val id: String = "original",
    val label: String = "Original",
    val estimatedBytes: Long? = null,
    val available: Boolean = true,
)

@Serializable
data class WatchTranscodeStartRequest(
    val jellyfinItemId: String,
    val profile: String,
)

@Serializable
data class WatchTranscodeJobResponse(
    val id: String = "",
    val itemId: String = "",
    val profile: String = "",
    val status: String = "queued",
    val progress: Float = 0f,
    val speed: String? = null,
    val etaSeconds: Int? = null,
    val sizeBytes: Long = 0L,
    val durationSeconds: Double = 0.0,
    val fileName: String = "",
    val encoder: String? = null,
    val error: String? = null,
    val downloadUrl: String = "",
)

@Serializable
data class OfflineSubtitleTrack(
    val index: Int = 0,
    val language: String = "",
    val displayTitle: String = "",
    val format: String = "vtt",
    val localFileName: String = "",
    val isDefault: Boolean = false,
    val isForced: Boolean = false,
    val isExternal: Boolean? = null,
    val etag: String? = null,
    val revision: String? = null,
)

@Serializable
data class OfflineWatchItem(
    val jellyfinItemId: String,
    val mediaSourceId: String = "",
    val tmdbId: Int = 0,
    val mediaType: String = "movie",
    val title: String = "Untitled",
    val subtitle: String? = null,
    val seriesId: String? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val fileName: String = "video.mp4",
    val mimeType: String = "video/mp4",
    val downloadUrl: String = "",
    val totalBytes: Long = 0L,
    val downloadedBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val status: OfflineDownloadStatus = OfflineDownloadStatus.QUEUED,
    val errorMessage: String? = null,
    val localVideoPath: String = "",
    val localPosterPath: String? = null,
    val localStillPath: String? = null,
    val remotePosterUrl: String? = null,
    val remoteStillUrl: String? = null,
    val subtitles: List<OfflineSubtitleTrack> = emptyList(),
    val pendingSubtitles: List<WatchDownloadSubtitleInfo> = emptyList(),
    val runtimeTicks: Long = 0L,
    val resumePositionTicks: Long = 0L,
    val resumeDirty: Boolean = false,
    val playbackEnded: Boolean? = null,
    val addedAtMs: Long = 0L,
    val completedAtMs: Long? = null,
    val downloadProfile: String = "original",
    val transcodeJobId: String? = null,
    val transcodeStatus: String? = null,
    val transcodeProgress: Float = 0f,
    val watchedAtMs: Long? = null,
    val activeTransport: String? = null,
) {
    val isCompleted: Boolean
        get() = status == OfflineDownloadStatus.COMPLETED && localVideoPath.isNotBlank()

    val isActive: Boolean
        get() = status == OfflineDownloadStatus.QUEUED || status == OfflineDownloadStatus.DOWNLOADING

    val isTranscoding: Boolean
        get() = !transcodeJobId.isNullOrBlank() &&
            (transcodeStatus == "queued" || transcodeStatus == "transcoding") &&
            status == OfflineDownloadStatus.DOWNLOADING

    val isWatched: Boolean
        get() = playbackEnded ?: (watchedAtMs != null ||
            (runtimeTicks > 0L && resumePositionTicks >= (runtimeTicks * 9L) / 10L))

    val playableResumeTicks: Long
        get() = if (isWatched) 0L else resumePositionTicks

    val profileBadgeLabel: String?
        get() = when (downloadProfile.trim().lowercase(Locale.US)) {
            "1080p" -> "1080p"
            "720p" -> "720p"
            else -> null
        }

    val isInProgressOrPaused: Boolean
        get() = status == OfflineDownloadStatus.QUEUED ||
            status == OfflineDownloadStatus.DOWNLOADING ||
            status == OfflineDownloadStatus.PAUSED ||
            status == OfflineDownloadStatus.FAILED

    val progressFraction: Float
        get() = when {
            status == OfflineDownloadStatus.COMPLETED -> 1f
            isTranscoding -> transcodeProgress.coerceIn(0f, 1f)
            totalBytes > 0L -> (downloadedBytes.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
            else -> 0f
        }

    val progressPercent: Int
        get() = (progressFraction * 100f).roundToInt().coerceIn(0, 100)

    val resumeProgressFraction: Float
        get() = if (runtimeTicks > 0L && resumePositionTicks > 0L) {
            (resumePositionTicks.toDouble() / runtimeTicks.toDouble()).toFloat().coerceIn(0f, 1f)
        } else {
            0f
        }
}

@Serializable
data class WatchDownloadSubtitleInfo(
    val index: Int = 0,
    val language: String = "",
    val displayTitle: String = "",
    val codec: String = "",
    val isDefault: Boolean = false,
    val isForced: Boolean = false,
    val isExternal: Boolean? = null,
    val format: String = "vtt",
    val fileName: String = "",
    val downloadUrl: String = "",
    val revision: String? = null,
)

@Serializable
data class RemoteSubtitleStreamInfo(
    val index: Int = 0,
    val language: String = "",
    val displayTitle: String = "",
    val codec: String = "",
    val isExternal: Boolean = false,
    val isDefault: Boolean = false,
    val isForced: Boolean = false,
    val deliveryUrl: String = "",
    val revision: String? = null,
)

data class OfflineSubtitleSyncPlan(
    val retained: List<OfflineSubtitleTrack>,
    val missingExternal: List<RemoteSubtitleStreamInfo>,
    val metadataChanged: Boolean,
    val staleFileNamesToDelete: List<String> = emptyList(),
)

data class OfflineSubtitleSyncResult(
    val item: OfflineWatchItem,
    val addedTracks: List<OfflineSubtitleTrack>,
    val metadataChanged: Boolean,
)

@Serializable
data class WatchDownloadInfoResponse(
    val jellyfinItemId: String = "",
    val mediaSourceId: String = "",
    val title: String = "",
    val subtitle: String? = null,
    val mediaType: String = "movie",
    val tmdbId: Int? = null,
    val seriesId: String? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val runtimeTicks: Long = 0L,
    val fileName: String = "video.mp4",
    val sizeBytes: Long = 0L,
    val mimeType: String = "video/mp4",
    val downloadUrl: String = "",
    val posterUrl: String? = null,
    val stillUrl: String? = null,
    val subtitles: List<WatchDownloadSubtitleInfo> = emptyList(),
    val transcodeAvailable: Boolean = false,
    val downloadProfiles: List<WatchDownloadProfileOption> = emptyList(),
    val lanBaseUrl: String = "",
    val lanDirectUrl: String = "",
    val lanServerId: String = "",
    val lanToken: String = "",
)

sealed interface WatchDownloadEnqueueResult {
    data class Enqueued(val item: OfflineWatchItem) : WatchDownloadEnqueueResult
    data class AlreadyDownloaded(val item: OfflineWatchItem) : WatchDownloadEnqueueResult
    data object TailscaleRequired : WatchDownloadEnqueueResult
    data class Error(val message: String) : WatchDownloadEnqueueResult
}

object WatchOfflineHelpers {
    const val TRANSPORT_LAN = "LAN"
    const val TRANSPORT_TAILSCALE = "Tailscale"
    const val TRANSPORT_CLOUDFLARE = "Cloudflare"

    private const val KB = 1024.0
    private const val MB = 1024.0 * 1024.0
    private const val GB = 1024.0 * 1024.0 * 1024.0

    fun classifyDownloadTransport(url: String?): String? {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val host = raw.toHttpUrlOrNull()?.host?.trim()?.lowercase(Locale.US)
            ?.takeIf { it.isNotEmpty() }
            ?: return null

        val octets = parseIpv4Octets(host)
        if (octets != null) {
            val a = octets[0]
            val b = octets[1]
            return when {
                a == 10 -> TRANSPORT_LAN
                a == 172 && b in 16..31 -> TRANSPORT_LAN
                a == 192 && b == 168 -> TRANSPORT_LAN
                a == 100 -> TRANSPORT_TAILSCALE
                else -> TRANSPORT_CLOUDFLARE
            }
        }

        return when {
            host == "ts.net" || host.endsWith(".ts.net") -> TRANSPORT_TAILSCALE
            else -> TRANSPORT_CLOUDFLARE
        }
    }

    private fun parseIpv4Octets(host: String): IntArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val out = IntArray(4)
        for (i in 0 until 4) {
            val v = parts[i].toIntOrNull() ?: return null
            if (v !in 0..255) return null
            out[i] = v
        }
        return out
    }

    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        return when {
            bytes >= GB -> String.format(Locale.US, "%.1f GB", bytes / GB)
            bytes >= MB -> String.format(Locale.US, "%.0f MB", bytes / MB)
            bytes >= KB -> String.format(Locale.US, "%.0f KB", bytes / KB)
            else -> "$bytes B"
        }
    }

    fun formatSpeed(bytesPerSec: Long): String {
        if (bytesPerSec <= 0L) return ""
        return when {
            bytesPerSec >= MB -> String.format(Locale.US, "%.1f MB/s", bytesPerSec / MB)
            bytesPerSec >= KB -> String.format(Locale.US, "%.0f KB/s", bytesPerSec / KB)
            else -> "$bytesPerSec B/s"
        }
    }

    fun formatStorageSummary(totalBytes: Long, completedCount: Int): String {
        val noun = if (completedCount == 1) "title" else "titles"
        return "${formatBytes(totalBytes)} downloaded · $completedCount $noun"
    }

    private val ISO_639_2B_TO_1: Map<String, String> = mapOf(
        "alb" to "sq",
        "arm" to "hy",
        "baq" to "eu",
        "bur" to "my",
        "chi" to "zh",
        "cze" to "cs",
        "dut" to "nl",
        "fre" to "fr",
        "geo" to "ka",
        "ger" to "de",
        "gre" to "el",
        "ice" to "is",
        "mac" to "mk",
        "mao" to "mi",
        "may" to "ms",
        "per" to "fa",
        "rum" to "ro",
        "slo" to "sk",
        "tib" to "bo",
        "wel" to "cy",
    )

    private val ISO_639_2_TO_1: Map<String, String> by lazy {
        buildMap {
            for (lang2 in Locale.getISOLanguages()) {
                val iso3 = runCatching {
                    Locale.forLanguageTag(lang2).isO3Language.lowercase(Locale.US)
                }.getOrNull()
                if (!iso3.isNullOrBlank()) {
                    putIfAbsent(iso3, lang2.lowercase(Locale.US))
                }
            }
            putAll(ISO_639_2B_TO_1)
        }
    }

    private val UNDETERMINED_LANGUAGES: Set<String> = setOf("und", "unknown", "zxx", "mul")

    fun canonicalLanguageTag(code: String?): String {
        val norm = code?.trim()?.lowercase(Locale.US).orEmpty()
        if (norm.isEmpty()) return ""
        val primary = norm.substringBefore('-').substringBefore('_').trim()
        if (primary.isEmpty() || primary in UNDETERMINED_LANGUAGES) return ""
        return ISO_639_2_TO_1[primary] ?: primary
    }

    fun languagesMatch(a: String?, b: String?): Boolean {
        val ca = canonicalLanguageTag(a)
        val cb = canonicalLanguageTag(b)
        if (ca.isEmpty() || cb.isEmpty()) return false
        if (ca == cb) return true
        val isoA = runCatching { Locale.forLanguageTag(ca).isO3Language.lowercase(Locale.US) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
        val isoB = runCatching { Locale.forLanguageTag(cb).isO3Language.lowercase(Locale.US) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
        if (isoA != null && isoB != null) {
            return isoA == isoB
        }
        return ca.take(2) == cb.take(2) && ca.length >= 2 && cb.length >= 2
    }

    private fun languagesCompatible(a: String?, b: String?): Boolean {
        val ca = canonicalLanguageTag(a)
        val cb = canonicalLanguageTag(b)
        if (ca.isEmpty() && cb.isEmpty()) return true
        if (ca.isEmpty() || cb.isEmpty()) return false
        return languagesMatch(ca, cb)
    }

    fun uniqueSubtitleFileName(
        index: Int,
        language: String,
        format: String,
        usedNames: Set<String>,
    ): String {
        val langSlug = language.replace(Regex("""[^a-zA-Z0-9_-]+"""), "").ifBlank { "und" }
        val ext = format.trim().lowercase(Locale.US).ifBlank { "vtt" }
        val base = sanitizeFileName("sub_${index}_${langSlug}", fallback = "sub_$index")
        var candidate = "$base.$ext"
        var suffix = 2
        while (candidate in usedNames) {
            candidate = "${base}_$suffix.$ext"
            suffix++
        }
        return candidate
    }

    /**
     * Compares saved offline subtitle sidecars against the server's current subtitle streams.
     * - Drops saved entries whose local files no longer exist on disk.
     * - Backfills `isExternal` metadata on legacy saved entries where possible.
     * - Identifies external server subtitles (`isExternal == true`) that are missing locally
     *   using 1-to-1 matching so newly added or re-indexed external tracks are always fetched.
     */
    fun planSubtitleSync(
        saved: List<OfflineSubtitleTrack>,
        serverTracks: List<RemoteSubtitleStreamInfo>,
        existingFileNames: Set<String>,
    ): OfflineSubtitleSyncPlan {
        val retained = saved
            .filter { it.localFileName.isNotBlank() && it.localFileName in existingFileNames }
            .toMutableList()
        var metadataChanged = retained.size != saved.size

        // Backfill isExternal on legacy entries that still match a server stream at the same index
        for (i in retained.indices) {
            val cur = retained[i]
            if (cur.isExternal == null) {
                val match = serverTracks.firstOrNull { srv ->
                    srv.index == cur.index &&
                        srv.isForced == cur.isForced &&
                        languagesCompatible(cur.language, srv.language)
                }
                if (match != null) {
                    retained[i] = cur.copy(isExternal = match.isExternal)
                    metadataChanged = true
                }
            }
        }

        val serverExternal = serverTracks.filter { it.isExternal && it.deliveryUrl.isNotBlank() }
        val consumedRetained = mutableSetOf<Int>()
        val staleRetainedIndices = mutableSetOf<Int>()
        val unmatchedServer = mutableListOf<RemoteSubtitleStreamInfo>()
        val missingExternal = mutableListOf<RemoteSubtitleStreamInfo>()

        // Pass 1: exact index + language + forced match
        for (srv in serverExternal) {
            val matchIdx = retained.indices.firstOrNull { idx ->
                if (idx in consumedRetained) return@firstOrNull false
                val cur = retained[idx]
                cur.index == srv.index &&
                    cur.isForced == srv.isForced &&
                    languagesCompatible(cur.language, srv.language)
            }
            if (matchIdx != null) {
                consumedRetained.add(matchIdx)
                val cur = retained[matchIdx]
                val revisionStale = !srv.revision.isNullOrBlank() && cur.revision != srv.revision
                if (revisionStale) {
                    staleRetainedIndices.add(matchIdx)
                    missingExternal.add(srv)
                    metadataChanged = true
                } else if (cur.isExternal != true) {
                    retained[matchIdx] = cur.copy(isExternal = true)
                    metadataChanged = true
                }
            } else {
                unmatchedServer.add(srv)
            }
        }

        // Pass 2: match shifted-index external tracks by (language, displayTitle, isForced)
        for (srv in unmatchedServer) {
            val matchIdx = retained.indices.firstOrNull { idx ->
                if (idx in consumedRetained) return@firstOrNull false
                val cur = retained[idx]
                val curIsExt = cur.isExternal == true ||
                    (cur.isExternal == null && cur.displayTitle.contains("external", ignoreCase = true))
                curIsExt &&
                    cur.isForced == srv.isForced &&
                    languagesCompatible(cur.language, srv.language) &&
                    cur.displayTitle.isNotBlank() &&
                    cur.displayTitle.equals(srv.displayTitle, ignoreCase = true)
            }
            if (matchIdx != null) {
                consumedRetained.add(matchIdx)
                val cur = retained[matchIdx]
                val revisionStale = !srv.revision.isNullOrBlank() && cur.revision != srv.revision
                if (revisionStale) {
                    staleRetainedIndices.add(matchIdx)
                    missingExternal.add(srv)
                    metadataChanged = true
                } else if (cur.isExternal != true) {
                    retained[matchIdx] = cur.copy(isExternal = true)
                    metadataChanged = true
                }
            } else {
                missingExternal.add(srv)
            }
        }

        val staleFileNames = staleRetainedIndices
            .mapNotNull { idx -> retained.getOrNull(idx)?.localFileName?.takeIf { it.isNotBlank() } }
        val finalRetained = if (staleRetainedIndices.isEmpty()) {
            retained
        } else {
            retained.filterIndexed { idx, _ -> idx !in staleRetainedIndices }
        }

        return OfflineSubtitleSyncPlan(
            retained = finalRetained,
            missingExternal = missingExternal,
            metadataChanged = metadataChanged,
            staleFileNamesToDelete = staleFileNames,
        )
    }

    fun sanitizeFileName(raw: String, fallback: String = "video.mp4"): String {
        val cleaned = raw
            .replace(Regex("""[\\/:*?"<>|\u0000-\u001F]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .replace(Regex("""\s+\."""), ".")
            .trim()
            .trim('.')
        return cleaned.ifEmpty { fallback }.take(160)
    }
}
