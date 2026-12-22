package com.neekhar.pccontrol.feature.watch.player

import com.neekhar.pccontrol.feature.seerr.WatchMediaSourceOption
import com.neekhar.pccontrol.feature.tvremote.TvSubtitleTrack
import com.neekhar.pccontrol.feature.watch.downloads.WatchOfflineHelpers
import kotlinx.serialization.Serializable
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.util.Locale

data class ExoEmbeddedTextTrack(
    val groupIndex: Int,
    val trackIndex: Int,
    val formatId: String? = null,
    val label: String? = null,
    val language: String? = null,
    val mimeType: String? = null,
    val isDefault: Boolean = false,
    val isForced: Boolean = false,
)

@Serializable
data class WatchPlaybackInfoRequest(
    val jellyfinItemId: String? = null,
    val tmdbId: Int? = null,
    val mediaType: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val maxBitrate: Long? = null,
    val audioStreamIndex: Int? = null,
    val mediaSourceId: String? = null,
)

@Serializable
data class WatchQualityOption(
    val id: String = "original",
    val label: String = "Original (Direct)",
    val maxBitrate: Long = 0L,
    val maxWidth: Int? = null,
    val streamUrl: String = "",
    val isHls: Boolean = false,
)

@Serializable
data class WatchAudioTrack(
    val index: Int = 0,
    val language: String = "",
    val displayTitle: String = "",
    val codec: String = "",
    val channels: Int? = null,
    val isDefault: Boolean = false,
)

@Serializable
data class WatchSubtitleTrack(
    val index: Int = 0,
    val language: String = "",
    val displayTitle: String = "",
    val codec: String = "",
    val isExternal: Boolean = false,
    val isDefault: Boolean = false,
    val isForced: Boolean = false,
    val deliveryUrl: String = "",
)

@Serializable
data class WatchChapter(
    val name: String = "",
    val startPositionTicks: Long = 0L,
    val imageUrl: String? = null,
)

@Serializable
data class WatchRemoteSubtitle(
    val id: String = "",
    val name: String = "",
    val format: String = "",
    val language: String = "eng",
    val downloadCount: Int? = null,
    val communityRating: Double? = null,
    val isHashMatch: Boolean = false,
    val isHearingImpaired: Boolean? = null,
    val providerName: String = "",
)

@Serializable
data class WatchSubtitleSearchResponse(
    val jellyfinItemId: String = "",
    val language: String = "eng",
    val mediaFileName: String? = null,
    val results: List<WatchRemoteSubtitle> = emptyList(),
)

@Serializable
data class WatchSubtitleDownloadRequest(
    val jellyfinItemId: String,
    val subtitleId: String,
)

@Serializable
data class WatchSubtitleDownloadResponse(
    val ok: Boolean = false,
    val jellyfinItemId: String = "",
    val subtitleId: String = "",
    val addedTrackIndex: Int? = null,
    val subtitleTracks: List<WatchSubtitleTrack> = emptyList(),
)

@Serializable
data class WatchSubtitleOffsetRequest(
    val jellyfinItemId: String,
    val subtitleStreamIndex: Int? = null,
    val offsetSeconds: Double,
)

@Serializable
data class WatchSubtitleOffsetResponse(
    val ok: Boolean = false,
    val jellyfinItemId: String = "",
    val offsetSeconds: Double = 0.0,
    val subtitleStreamIndex: Int? = null,
    val subtitleTracks: List<WatchSubtitleTrack> = emptyList(),
    val error: String? = null,
)

@Serializable
data class WatchSubtitleCue(
    val index: Int = 0,
    val startMs: Long = 0L,
    val endMs: Long = 0L,
    val text: String = "",
)

@Serializable
data class WatchSubtitleCuesResponse(
    val ok: Boolean = false,
    val itemId: String = "",
    val subtitleIndex: Int = -1,
    val positionMs: Long = 0L,
    val windowMs: Long = 20_000L,
    val isExternal: Boolean = false,
    val canWrite: Boolean = false,
    val canAutoSync: Boolean? = null,
    val canShiftFile: Boolean? = null,
    val hasBackup: Boolean = false,
    val cues: List<WatchSubtitleCue> = emptyList(),
    val error: String? = null,
)

@Serializable
data class WatchSubtitleAutoSyncRequest(
    val itemId: String,
    val subtitleIndex: Int,
    val mediaSourceId: String? = null,
    val reloadTv: Boolean? = null,
    val sessionId: String? = null,
    val deviceName: String? = null,
)

@Serializable
data class WatchSubtitleAutoSyncResponse(
    val ok: Boolean = false,
    val itemId: String = "",
    val subtitleIndex: Int = -1,
    val offsetMs: Long = 0L,
    val offsetSeconds: Double = 0.0,
    val framerateScale: Double? = null,
    val score: Double? = null,
    val hasBackup: Boolean = false,
    val subtitleTracks: List<WatchSubtitleTrack> = emptyList(),
    val tvReloaded: Boolean = false,
    val tvSubtitleTracks: List<TvSubtitleTrack> = emptyList(),
    val error: String? = null,
)

@Serializable
data class WatchSubtitleShiftRequest(
    val itemId: String,
    val subtitleIndex: Int,
    val offsetMs: Long,
    val mediaSourceId: String? = null,
    val reloadTv: Boolean? = null,
    val sessionId: String? = null,
    val deviceName: String? = null,
)

@Serializable
data class WatchSubtitleShiftResponse(
    val ok: Boolean = false,
    val itemId: String = "",
    val subtitleIndex: Int = -1,
    val offsetMs: Long = 0L,
    val cuesShifted: Int = 0,
    val hasBackup: Boolean = false,
    val subtitleTracks: List<WatchSubtitleTrack> = emptyList(),
    val tvReloaded: Boolean = false,
    val tvSubtitleTracks: List<TvSubtitleTrack> = emptyList(),
    val error: String? = null,
)

@Serializable
data class WatchSubtitleRestoreRequest(
    val itemId: String,
    val subtitleIndex: Int,
    val mediaSourceId: String? = null,
    val reloadTv: Boolean? = null,
    val sessionId: String? = null,
    val deviceName: String? = null,
)

@Serializable
data class WatchSubtitleRestoreResponse(
    val ok: Boolean = false,
    val itemId: String = "",
    val subtitleIndex: Int = -1,
    val restored: Boolean = false,
    val hasBackup: Boolean = false,
    val subtitleTracks: List<WatchSubtitleTrack> = emptyList(),
    val tvReloaded: Boolean = false,
    val tvSubtitleTracks: List<TvSubtitleTrack> = emptyList(),
    val error: String? = null,
)

enum class PlayerAspectMode(val label: String) {
    FIT("Fit"),
    FILL("Fill"),
    RATIO_16_9("16:9");

    fun next(): PlayerAspectMode = when (this) {
        FIT -> FILL
        FILL -> RATIO_16_9
        RATIO_16_9 -> FIT
    }
}

enum class SleepTimerPreset(val label: String, val durationMinutes: Int?) {
    OFF("Off", null),
    MIN_15("15 min", 15),
    MIN_30("30 min", 30),
    MIN_60("60 min", 60),
    END_OF_EPISODE("End of episode", 0);
}

@Serializable
data class WatchMediaSegment(
    val type: String = "",
    val startTicks: Long = 0L,
    val endTicks: Long = 0L,
) {
    val startMs: Long get() = WatchPlayerHelpers.ticksToMs(startTicks)
    val endMs: Long get() = WatchPlayerHelpers.ticksToMs(endTicks)
    val key: String get() = "$type:$startTicks:$endTicks"
}

@Serializable
data class WatchTrickplayInfo(
    val width: Int = 320,
    val height: Int = 180,
    val tileWidth: Int = 10,
    val tileHeight: Int = 10,
    val thumbnailCount: Int = 0,
    val intervalMs: Long = 10_000L,
    val tileUrlTemplate: String = "",
)

data class TrickplayFrame(
    val frameIndex: Int,
    val tileIndex: Int,
    val row: Int,
    val col: Int,
    val tileUrl: String,
)

@Serializable
data class WatchNextEpisode(
    val jellyfinItemId: String = "",
    val title: String = "",
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val stillUrl: String? = null,
) {
    val label: String
        get() = buildList {
            if (seasonNumber != null && episodeNumber != null) {
                add("S$seasonNumber · E$episodeNumber")
            } else if (episodeNumber != null) {
                add("E$episodeNumber")
            }
            if (title.isNotBlank()) add(title)
        }.joinToString(" · ")
}

@Serializable
data class WatchPlaybackInfoResponse(
    val jellyfinItemId: String = "",
    val mediaSourceId: String = "",
    val mediaSources: List<WatchMediaSourceOption> = emptyList(),
    val playSessionId: String = "",
    val title: String = "",
    val subtitle: String? = null,
    val mediaType: String = "movie",
    val tmdbId: Int? = null,
    val seriesId: String? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val backdropUrl: String? = null,
    val posterUrl: String? = null,
    val runtimeTicks: Long = 0L,
    val resumePositionTicks: Long = 0L,
    val hlsUrl: String = "",
    val directStreamUrl: String = "",
    val recommendedQualityId: String = "original",
    val qualityOptions: List<WatchQualityOption> = emptyList(),
    val audioTracks: List<WatchAudioTrack> = emptyList(),
    val subtitleTracks: List<WatchSubtitleTrack> = emptyList(),
    val subtitleOffsetSeconds: Double = 0.0,
    val chapters: List<WatchChapter> = emptyList(),
    val nextEpisode: WatchNextEpisode? = null,
    val segments: List<WatchMediaSegment> = emptyList(),
    val trickplay: WatchTrickplayInfo? = null,
    val lanBaseUrl: String = "",
    val lanDirectUrl: String = "",
    val lanServerId: String = "",
    val lanToken: String = "",
)

@Serializable
data class WatchProgressRequest(
    val jellyfinItemId: String,
    val mediaSourceId: String = "",
    val playSessionId: String = "",
    val positionTicks: Long = 0L,
    val runtimeTicks: Long = 0L,
    val event: String = "progress",
    val completed: Boolean = false,
    val isPaused: Boolean = false,
)

enum class WatchPlayerSheet {
    NONE,
    QUALITY,
    TRACKS,
    CHAPTERS,
    SPEED,
    SYNCPLAY,
    ROOM_CHAT,
}

object WatchPlayerHelpers {
    const val TICKS_PER_MS = 10_000L
    const val NEXT_EPISODE_THRESHOLD_MS = 15_000L
    val SPEED_OPTIONS: List<Float> = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
    val AUDIO_BOOST_DB_OPTIONS: List<Int> = listOf(0, 3, 6, 10)
    val SUBTITLE_FONT_SIZE_PRESETS: List<Pair<String, String>> = listOf(
        "small" to "S",
        "medium" to "M",
        "large" to "L",
        "xl" to "XL",
    )
    val SUBTITLE_BG_OPACITY_PRESETS: List<Pair<Int, String>> = listOf(
        0 to "Off",
        100 to "Light",
        170 to "Med",
        230 to "Solid",
    )

    fun subtitleFractionalTextSize(preset: String): Float = when (preset.trim().lowercase(Locale.US)) {
        "small" -> 0.045f
        "large" -> 0.074f
        "xl" -> 0.090f
        else -> 0.058f
    }

    fun formatSleepTimerShort(preset: SleepTimerPreset, remainingSec: Int?): String? = when (preset) {
        SleepTimerPreset.OFF -> null
        SleepTimerPreset.END_OF_EPISODE -> "End"
        else -> {
            val sec = (remainingSec ?: ((preset.durationMinutes ?: 0) * 60)).coerceAtLeast(0)
            val mins = (sec + 59) / 60
            "${mins}m"
        }
    }

    fun formatSubtitleOffset(offsetSec: Double): String {
        val rounded = kotlin.math.round(offsetSec * 10.0) / 10.0
        return when {
            kotlin.math.abs(rounded) < 0.05 -> "0.0s"
            rounded > 0.0 -> String.format(Locale.US, "+%.1fs", rounded)
            else -> String.format(Locale.US, "%.1fs", rounded)
        }
    }

    const val SUBTITLE_OFFSET_MIN_MS = -300_000L
    const val SUBTITLE_OFFSET_MAX_MS = 300_000L

    fun formatSubtitleOffsetMs(offsetMs: Long): String {
        if (offsetMs == 0L) return "0.0s (0 ms)"
        val sign = if (offsetMs > 0L) "+" else "-"
        val absMs = kotlin.math.abs(offsetMs)
        val secs = absMs / 1000.0
        return String.format(Locale.US, "%s%.2fs (%s%d ms)", sign, secs, sign, absMs)
    }

    fun formatSubtitleOffsetShort(offsetMs: Long): String {
        if (offsetMs == 0L) return "0.0s"
        val sign = if (offsetMs > 0L) "+" else "-"
        val absMs = kotlin.math.abs(offsetMs)
        return if (absMs % 100L == 0L) {
            String.format(Locale.US, "%s%.1fs", sign, absMs / 1000.0)
        } else {
            String.format(Locale.US, "%s%.2fs", sign, absMs / 1000.0)
        }
    }

    fun computeHeardItNowOffsetMs(currentPlaybackMs: Long, cueStartMs: Long): Long {
        return (currentPlaybackMs - cueStartMs).coerceIn(SUBTITLE_OFFSET_MIN_MS, SUBTITLE_OFFSET_MAX_MS)
    }

    fun isLocalFileUri(uri: String?): Boolean {
        if (uri.isNullOrBlank()) return false
        return uri.trim().startsWith("file:", ignoreCase = true)
    }

    fun toLocalFileUri(file: File): String {
        val rawPath = file.absolutePath.replace('\\', '/')
        val normalizedPath = if (rawPath.startsWith("/")) rawPath else "/$rawPath"
        return URI("file", "", normalizedPath, null, null).toASCIIString()
    }

    fun resolveLocalFile(uri: String): File {
        val trimmed = uri.trim()
        runCatching {
            val parsed = URI(trimmed)
            if (parsed.scheme.equals("file", ignoreCase = true) && !parsed.path.isNullOrEmpty()) {
                return File(parsed.path)
            }
        }
        val withoutScheme = trimmed
            .replaceFirst(Regex("^file:(?://)?", RegexOption.IGNORE_CASE), "")
            .substringBefore('?')
            .substringBefore('#')
        val decoded = runCatching {
            URLDecoder.decode(withoutScheme.replace("+", "%2B"), Charsets.UTF_8.name())
        }.getOrDefault(withoutScheme)
        return File(decoded)
    }

    fun withSubtitleQueryParams(
        url: String,
        offsetMs: Long = 0L,
        cacheBust: Long = 0L,
    ): String {
        if (url.isBlank() || isLocalFileUri(url)) return url
        val qIdx = url.indexOf('?')
        val base = if (qIdx >= 0) url.substring(0, qIdx) else url
        val existingParams = if (qIdx >= 0) {
            url.substring(qIdx + 1)
                .split('&')
                .filter { part ->
                    part.isNotBlank() &&
                        !part.startsWith("offsetMs=", ignoreCase = true) &&
                        !part.startsWith("v=", ignoreCase = true)
                }
        } else {
            emptyList()
        }
        val params = buildList {
            addAll(existingParams)
            if (offsetMs != 0L) add("offsetMs=$offsetMs")
            if (cacheBust > 0L) add("v=$cacheBust")
        }
        return if (params.isEmpty()) base else "$base?${params.joinToString("&")}"
    }
    val SUBTITLE_LANGUAGES: List<Pair<String, String>> = listOf(
        "eng" to "English",
        "hin" to "Hindi",
        "spa" to "Spanish",
        "jpn" to "Japanese",
        "fre" to "French",
    )

    private val UNSUPPORTED_DIRECT_AUDIO_CODECS: Set<String> = setOf(
        "truehd",
        "true-hd",
        "mlp",
        "dts",
        "dca",
        "dtshd",
        "dts-hd",
        "dts_hd",
        "dts-hd ma",
        "dts-hd hra",
        "dts:x",
    )

    fun isUnsupportedDirectAudioCodec(codec: String?): Boolean {
        val norm = codec?.trim()?.lowercase(Locale.US)?.removePrefix("audio/") ?: return false
        if (norm.isEmpty()) return false
        return norm in UNSUPPORTED_DIRECT_AUDIO_CODECS ||
            norm.startsWith("truehd") ||
            norm.startsWith("true-hd") ||
            norm.startsWith("dts") ||
            norm == "dca" ||
            norm == "mlp"
    }

    fun selectHlsFallbackQuality(options: List<WatchQualityOption>): WatchQualityOption? {
        return options.firstOrNull { it.isHls && it.id == "1080p" }
            ?: options.firstOrNull { it.isHls }
    }

    /**
     * Decide which subtitle tracks should be attached as ExoPlayer `SubtitleConfiguration` sidecars.
     *
     * - External tracks (`isExternal == true`) and local offline files (`file://`) serve
     *   instantaneously with zero server-side ffmpeg extraction and are always attached.
     * - Embedded container tracks (`isExternal == false`) are NEVER attached via HTTP in Direct Play
     *   (ExoPlayer demuxes MKV/MP4 text subtitles natively at 0ms latency).
     * - In HLS mode, embedded tracks are NOT attached eagerly on startup; only the single embedded
     *   track explicitly chosen by the user (`hlsAttachedSubtitleId`) is attached on demand.
     */
    fun subtitlesToAttach(
        tracks: List<PlayerSubtitleEntry>,
        isHls: Boolean,
        hlsAttachedSubtitleId: String?,
        forceAttachSubtitleId: String? = null,
    ): List<PlayerSubtitleEntry> {
        return tracks.filter { sub ->
            if (sub.uri.isBlank()) return@filter false
            if (sub.isExternal || isLocalFileUri(sub.uri)) {
                true
            } else if (forceAttachSubtitleId != null && sub.id == forceAttachSubtitleId) {
                true
            } else {
                isHls && hlsAttachedSubtitleId != null && sub.id == hlsAttachedSubtitleId
            }
        }
    }

    fun languagesMatch(a: String?, b: String?): Boolean = WatchOfflineHelpers.languagesMatch(a, b)

    fun matchesAttachedSubtitleId(fmtId: String?, targetId: String): Boolean {
        if (fmtId.isNullOrBlank() || targetId.isBlank()) return false
        return fmtId == targetId || fmtId.endsWith(":$targetId") || fmtId.endsWith("/$targetId")
    }

    fun displayLanguageName(code: String?): String {
        val canonical = WatchOfflineHelpers.canonicalLanguageTag(code)
        if (canonical.isEmpty()) return ""
        val display = runCatching {
            Locale.forLanguageTag(canonical).getDisplayLanguage(Locale.ENGLISH)
        }.getOrNull()?.trim().orEmpty()
        if (display.isEmpty()) return canonical.uppercase(Locale.US)
        if (display.equals(canonical, ignoreCase = true) && canonical.length <= 3) {
            return canonical.uppercase(Locale.US)
        }
        return display.replaceFirstChar { ch ->
            if (ch.isLowerCase()) ch.titlecase(Locale.ENGLISH) else ch.toString()
        }
    }

    fun formatEmbeddedSubtitleLabel(
        language: String?,
        rawLabel: String?,
        isForced: Boolean = false,
        fallbackNumber: Int = 1,
    ): String {
        val cleanRaw = rawLabel?.trim().orEmpty()
        val langName = displayLanguageName(language)
        val base = when {
            cleanRaw.isNotEmpty() && langName.isNotEmpty() -> {
                if (cleanRaw.contains(langName, ignoreCase = true)) {
                    cleanRaw
                } else {
                    "$langName · $cleanRaw"
                }
            }
            cleanRaw.isNotEmpty() -> cleanRaw
            langName.isNotEmpty() -> langName
            else -> "Subtitle $fallbackNumber"
        }
        return if (isForced && !base.contains("forced", ignoreCase = true)) {
            "$base (Forced)"
        } else {
            base
        }
    }

    private val SUBTITLE_VARIANT_TAGS: List<Regex> = listOf(
        Regex("""\bsdh\b""", RegexOption.IGNORE_CASE),
        Regex("""\bcommentary\b""", RegexOption.IGNORE_CASE),
        Regex("""\bsigns\b""", RegexOption.IGNORE_CASE),
    )

    private fun hasConflictingVariantTag(a: String, b: String): Boolean {
        return SUBTITLE_VARIANT_TAGS.any { rx ->
            rx.containsMatchIn(a) != rx.containsMatchIn(b)
        }
    }

    private fun isLikelyServerExternal(entry: PlayerSubtitleEntry): Boolean {
        entry.isServerExternal?.let { return it }
        return entry.label.contains("external", ignoreCase = true)
    }

    /**
     * Merges offline sidecar subtitle files with embedded container text tracks reported by
     * ExoPlayer's `onTracksChanged`.
     * - Deduplicates non-external sidecars (previously extracted from embedded streams) 1-to-1
     *   against matching embedded tracks so the selector never shows duplicate rows.
     * - Preserves true external sidecars alongside embedded tracks (disambiguating colliding labels).
     * - Guarantees unique track IDs for Compose list keys.
     */
    fun mergeOfflineSubtitles(
        sidecars: List<PlayerSubtitleEntry>,
        embedded: List<ExoEmbeddedTextTrack>,
    ): List<PlayerSubtitleEntry> {
        val dedupableSidecarIndices = sidecars.indices
            .filter { !isLikelyServerExternal(sidecars[it]) }
            .toMutableList()
        val consumedSidecarIndices = mutableSetOf<Int>()

        val survivingEmbedded = mutableListOf<PlayerSubtitleEntry>()
        val seenEmbeddedKeys = mutableSetOf<String>()

        for (track in embedded) {
            val dedupeKey = "${track.groupIndex}:${track.trackIndex}"
            if (!seenEmbeddedKeys.add(dedupeKey)) continue

            val rawLabel = formatEmbeddedSubtitleLabel(
                language = track.language,
                rawLabel = track.label,
                isForced = track.isForced,
                fallbackNumber = track.groupIndex + 1,
            )
            val embLang = WatchOfflineHelpers.canonicalLanguageTag(track.language)

            val matchingSidecarIdx = dedupableSidecarIndices.firstOrNull { sIdx ->
                if (sIdx in consumedSidecarIndices) return@firstOrNull false
                val s = sidecars[sIdx]
                if (s.isForced != track.isForced) return@firstOrNull false
                if (hasConflictingVariantTag(s.label, rawLabel)) return@firstOrNull false
                val sLang = WatchOfflineHelpers.canonicalLanguageTag(s.language)
                when {
                    sLang.isNotEmpty() && embLang.isNotEmpty() -> WatchOfflineHelpers.languagesMatch(sLang, embLang)
                    sLang.isEmpty() && embLang.isEmpty() -> s.label.equals(rawLabel, ignoreCase = true)
                    else -> false
                }
            }
            if (matchingSidecarIdx != null) {
                consumedSidecarIndices.add(matchingSidecarIdx)
                continue
            }

            survivingEmbedded.add(
                PlayerSubtitleEntry(
                    id = "exo:${track.groupIndex}:${track.trackIndex}",
                    label = rawLabel,
                    language = embLang.ifEmpty { track.language.orEmpty().trim() },
                    uri = "",
                    format = "",
                    isExternal = false,
                    isDefault = track.isDefault,
                    isForced = track.isForced,
                    isServerExternal = false,
                    exoEmbeddedGroupIndex = track.groupIndex,
                    exoTrackIndex = track.trackIndex,
                    exoFormatId = track.formatId,
                ),
            )
        }

        val sidecarLabelsLower = sidecars.map { it.label.trim().lowercase(Locale.US) }.toSet()
        val disambiguatedEmbedded = survivingEmbedded.map { entry ->
            val norm = entry.label.trim().lowercase(Locale.US)
            if (norm in sidecarLabelsLower && !entry.label.contains("embedded", ignoreCase = true)) {
                entry.copy(label = "${entry.label} (Embedded)")
            } else {
                entry
            }
        }

        val combined = sidecars + disambiguatedEmbedded
        val labelCounts = mutableMapOf<String, Int>()
        val usedIds = mutableSetOf<String>()
        return combined.mapIndexed { idx, entry ->
            val normLabel = entry.label.trim().lowercase(Locale.US)
            val count = (labelCounts[normLabel] ?: 0) + 1
            labelCounts[normLabel] = count
            val finalLabel = if (count > 1) "${entry.label} ($count)" else entry.label
            val finalId = if (usedIds.add(entry.id)) {
                entry.id
            } else {
                var candidate = "${entry.id}_$idx"
                while (!usedIds.add(candidate)) {
                    candidate = "${candidate}_x"
                }
                candidate
            }
            if (finalLabel != entry.label || finalId != entry.id) {
                entry.copy(id = finalId, label = finalLabel)
            } else {
                entry
            }
        }
    }

    fun ticksToMs(ticks: Long): Long = if (ticks <= 0L) 0L else ticks / TICKS_PER_MS

    fun msToTicks(ms: Long): Long = if (ms <= 0L) 0L else ms * TICKS_PER_MS

    fun formatTimeMs(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, mins, secs)
        } else {
            String.format(Locale.US, "%02d:%02d", mins, secs)
        }
    }

    fun formatSpeed(speed: Float): String = when (speed) {
        0.75f -> "0.75x"
        1.0f -> "1x"
        1.25f -> "1.25x"
        1.5f -> "1.5x"
        2.0f -> "2x"
        else -> String.format(Locale.US, "%.2gx", speed)
    }

    fun shouldShowNextEpisodeOverlay(
        positionMs: Long,
        durationMs: Long,
        isEnded: Boolean,
        hasNextEpisode: Boolean,
        dismissed: Boolean,
        inOutroSegment: Boolean = false,
    ): Boolean {
        if (!hasNextEpisode || dismissed) return false
        if (isEnded || inOutroSegment) return true
        if (durationMs <= 0L) return false
        val remaining = durationMs - positionMs
        return remaining in 0L..NEXT_EPISODE_THRESHOLD_MS
    }

    private val SKIPPABLE_SEGMENT_TYPES: Set<String> = setOf(
        "intro",
        "outro",
        "recap",
        "preview",
        "commercial",
    )

    fun activeSegment(
        segments: List<WatchMediaSegment>,
        positionMs: Long,
    ): WatchMediaSegment? {
        if (segments.isEmpty() || positionMs < 0L) return null
        return segments.firstOrNull { seg ->
            val normType = seg.type.trim().lowercase(Locale.US)
            if (normType !in SKIPPABLE_SEGMENT_TYPES) return@firstOrNull false
            if (seg.endTicks <= seg.startTicks) return@firstOrNull false
            val startMs = seg.startMs
            val endMs = seg.endMs
            endMs > startMs && positionMs >= startMs && positionMs < endMs
        }
    }

    fun segmentButtonLabel(
        type: String,
        hasNextEpisode: Boolean = false,
    ): String = when (type.trim().lowercase(Locale.US)) {
        "intro" -> "Skip Intro"
        "recap" -> "Skip Recap"
        "outro" -> if (hasNextEpisode) "Next Episode" else "Skip Credits"
        "preview" -> "Skip Preview"
        "commercial" -> "Skip Ad"
        else -> "Skip"
    }

    fun trickplayFrameForPosition(
        trickplay: WatchTrickplayInfo,
        positionMs: Long,
    ): TrickplayFrame? {
        if (
            trickplay.width <= 0 ||
            trickplay.height <= 0 ||
            trickplay.tileWidth <= 0 ||
            trickplay.tileHeight <= 0 ||
            trickplay.thumbnailCount <= 0 ||
            trickplay.intervalMs <= 0L ||
            trickplay.tileUrlTemplate.isBlank()
        ) {
            return null
        }
        val safePosMs = positionMs.coerceAtLeast(0L)
        val frameIdx = (safePosMs / trickplay.intervalMs)
            .coerceIn(0L, (trickplay.thumbnailCount - 1).toLong())
            .toInt()
        val tilesPerSheet = trickplay.tileWidth * trickplay.tileHeight
        val tileIndex = frameIdx / tilesPerSheet
        val inTile = frameIdx % tilesPerSheet
        val row = inTile / trickplay.tileWidth
        val col = inTile % trickplay.tileWidth
        val tileUrl = trickplay.tileUrlTemplate.replace("{tileIndex}", tileIndex.toString())
        return TrickplayFrame(
            frameIndex = frameIdx,
            tileIndex = tileIndex,
            row = row,
            col = col,
            tileUrl = tileUrl,
        )
    }

    fun activeChapterIndex(
        chapters: List<WatchChapter>,
        positionMs: Long,
    ): Int {
        if (chapters.isEmpty() || positionMs < 0L) return -1
        var matchedIdx = -1
        var bestStart = Long.MIN_VALUE
        chapters.forEachIndexed { idx, ch ->
            val startMs = ticksToMs(ch.startPositionTicks)
            if (startMs <= positionMs && startMs >= bestStart) {
                bestStart = startMs
                matchedIdx = idx
            }
        }
        return matchedIdx
    }

    fun activeChapterTitle(
        chapters: List<WatchChapter>,
        positionMs: Long,
    ): String? {
        if (chapters.isEmpty() || positionMs < 0L) return null
        var matched: WatchChapter? = null
        var bestStart = Long.MIN_VALUE
        for (ch in chapters) {
            val startMs = ticksToMs(ch.startPositionTicks)
            if (startMs <= positionMs && startMs >= bestStart && ch.name.isNotBlank()) {
                bestStart = startMs
                matched = ch
            }
        }
        return matched?.name?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun formatSubtitleMeta(sub: WatchRemoteSubtitle): String {
        return buildList {
            sub.format.trim().takeIf { it.isNotEmpty() }?.let { add(it.uppercase(Locale.US)) }
            sub.providerName.trim().takeIf { it.isNotEmpty() }?.let { add(it) }
            val dl = sub.downloadCount
            if (dl != null && dl > 0) {
                val formatted = when {
                    dl >= 1_000_000 -> String.format(Locale.US, "%.1fM", dl / 1_000_000.0)
                    dl >= 1_000 -> String.format(Locale.US, "%.1fk", dl / 1_000.0)
                    else -> dl.toString()
                }
                add("$formatted dl")
            }
            val rating = sub.communityRating
            if (rating != null && rating > 0.0) {
                add(String.format(Locale.US, "★ %.1f", rating))
            }
        }.joinToString(" · ")
    }

    fun selectInitialQuality(
        options: List<WatchQualityOption>,
        recommendedId: String?,
    ): WatchQualityOption? {
        if (options.isEmpty()) return null
        if (!recommendedId.isNullOrBlank()) {
            options.firstOrNull { it.id == recommendedId }?.let { return it }
        }
        return options.firstOrNull { it.id == "1080p" } ?: options.first()
    }

    fun withAudioStreamIndex(url: String, audioIndex: Int): String {
        if (url.isBlank()) return url
        val regex = Regex("""([?&])AudioStreamIndex=\d+""", RegexOption.IGNORE_CASE)
        return if (regex.containsMatchIn(url)) {
            regex.replace(url) { m -> "${m.groupValues[1]}AudioStreamIndex=$audioIndex" }
        } else {
            val sep = if ('?' in url) "&" else "?"
            "$url${sep}AudioStreamIndex=$audioIndex"
        }
    }

    fun computeDragBrightness(startBrightness: Float, verticalDeltaFraction: Float): Float {
        // Dragging up (negative dy -> positive upward fraction) increases brightness
        return (startBrightness + verticalDeltaFraction).coerceIn(0.05f, 1.0f)
    }

    fun computeDragVolume(startVolume: Int, maxVolume: Int, verticalDeltaFraction: Float): Int {
        if (maxVolume <= 0) return 0
        val startFrac = startVolume.toFloat() / maxVolume.toFloat()
        val nextFrac = (startFrac + verticalDeltaFraction).coerceIn(0f, 1f)
        return (nextFrac * maxVolume).toInt().coerceIn(0, maxVolume)
    }

    /**
     * Adjusts media stream volume from a mouse wheel or trackpad vertical scroll event.
     * Negative `scrollDeltaY` (wheel up) increases volume; positive decreases volume.
     */
    fun computeWheelVolume(currentVolume: Int, maxVolume: Int, scrollDeltaY: Float): Int {
        if (maxVolume <= 0) return 0
        val clampedCurrent = currentVolume.coerceIn(0, maxVolume)
        if (scrollDeltaY == 0f || !scrollDeltaY.isFinite()) return clampedCurrent
        val step = kotlin.math.max(1, kotlin.math.round(maxVolume / 15f).toInt())
        val direction = if (scrollDeltaY < 0f) 1 else -1
        return (clampedCurrent + direction * step).coerceIn(0, maxVolume)
    }

    /**
     * Maps a pointer X coordinate along the scrubber bar to a clamped media timestamp in ms.
     */
    fun computeHoverScrubPositionMs(pointerX: Float, barWidthPx: Float, durationMs: Long): Long {
        if (barWidthPx <= 0f || durationMs <= 0L || !pointerX.isFinite()) return 0L
        val frac = (pointerX / barWidthPx).coerceIn(0f, 1f)
        return (frac * durationMs).toLong().coerceIn(0L, durationMs)
    }
}
