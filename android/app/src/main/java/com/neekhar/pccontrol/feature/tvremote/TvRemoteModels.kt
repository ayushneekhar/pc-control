package com.neekhar.pccontrol.feature.tvremote

import com.neekhar.pccontrol.feature.watch.player.WatchChapter
import com.neekhar.pccontrol.feature.watch.player.WatchMediaSegment
import com.neekhar.pccontrol.feature.watch.player.WatchPlayerHelpers
import com.neekhar.pccontrol.feature.watch.player.WatchTrickplayInfo
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToLong

@Serializable
data class TvNowPlaying(
    val itemId: String = "",
    val name: String = "",
    val type: String = "",
    val seriesId: String? = null,
    val seriesName: String? = null,
    val seasonName: String? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val year: Int? = null,
    val tmdbId: Int? = null,
    val posterUrl: String? = null,
    val backdropUrl: String? = null,
) {
    val isEpisode: Boolean get() = type.equals("Episode", ignoreCase = true)
}

@Serializable
data class TvAudioTrack(
    val index: Int,
    val displayTitle: String = "",
    val language: String? = null,
    val codec: String? = null,
    val channels: Int? = null,
    val isDefault: Boolean = false,
)

@Serializable
data class TvSubtitleTrack(
    val index: Int,
    val displayTitle: String = "",
    val language: String? = null,
    val codec: String? = null,
    val isExternal: Boolean = false,
    val isDefault: Boolean = false,
)

@Serializable
data class TvDeviceInfo(
    val sessionId: String = "",
    val deviceName: String = "",
    val client: String? = null,
    val userName: String? = null,
    val isTv: Boolean = false,
    val isPlaying: Boolean = false,
    val nowPlayingTitle: String? = null,
)

@Serializable
data class TvDevicesResponse(
    val ok: Boolean = false,
    val devices: List<TvDeviceInfo> = emptyList(),
    val defaultDevice: String? = null,
)

@Serializable
data class TvSessionResponse(
    val connected: Boolean = false,
    val sessionId: String? = null,
    val deviceName: String = "TV",
    val client: String? = null,
    val appVersion: String? = null,
    val isPlaying: Boolean = false,
    val isPaused: Boolean = false,
    val isMuted: Boolean = false,
    val volumeLevel: Int? = null,
    val playbackRate: Float? = null,
    val positionTicks: Long = 0L,
    val runTimeTicks: Long = 0L,
    val positionSeconds: Double = 0.0,
    val durationSeconds: Double = 0.0,
    val canSeek: Boolean = false,
    val audioStreamIndex: Int? = null,
    val subtitleStreamIndex: Int? = null,
    val nowPlaying: TvNowPlaying? = null,
    val audioTracks: List<TvAudioTrack> = emptyList(),
    val subtitleTracks: List<TvSubtitleTrack> = emptyList(),
    val segments: List<WatchMediaSegment> = emptyList(),
    val chapters: List<WatchChapter> = emptyList(),
    val trickplay: WatchTrickplayInfo? = null,
    val supportedCommands: List<String> = emptyList(),
)

@Serializable
data class TvStreamEvent(
    val session: TvSessionResponse,
    val devices: List<TvDeviceInfo>? = null,
)

@Serializable
data class TvCommandRequest(
    val sessionId: String? = null,
    val deviceName: String? = null,
    val command: String,
    val seekPositionTicks: Long? = null,
    val positionSeconds: Double? = null,
    val deltaSeconds: Double? = null,
    val index: Int? = null,
    val volume: Int? = null,
    val playbackRate: Float? = null,
)

@Serializable
data class TvCommandResponse(
    val ok: Boolean = false,
    val command: String? = null,
    val sessionId: String? = null,
    val positionTicks: Long? = null,
    val positionSeconds: Double? = null,
    val code: String? = null,
    val error: String? = null,
)

enum class TvSkipNavMode {
    NONE,
    EPISODE,
    CHAPTER,
}

object TvRemoteFormatters {
    const val TICKS_PER_SECOND: Long = 10_000_000L
    const val CHAPTER_RESTART_THRESHOLD_MS: Long = 3_000L
    val SPEED_OPTIONS: List<Float> = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)

    private val AUDIO_NOISE_REGEX = Regex(
        """\b(?:dolby\s+digital|dolby\s+truehd|dolby\s+atmos|truehd|atmos|dts-hd\s*(?:ma|hra)?|dts:x|dts|eac3|e-ac-3|ac3|ac-3|aac|flac|opus|vorbis|mp3|pcm|lpcm|alac|surround|default|stereo|mono|7\.1|5\.1|2\.0|2ch|6ch|8ch)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val SUBTITLE_NOISE_REGEX = Regex(
        """\b(?:subrip|srt|pgssub|pgs|dvdsub|vobsub|webvtt|vtt|ass|ssa|substation\s*alpha|mov_text|tx3g|txt|external|embedded|default|sdh|cc|forced|signs\s*(?:&|and)\s*songs|signs|commentary|hearing\s+impaired|closed\s+captions?)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val CHANNEL_71_REGEX = Regex("""\b7\.1\b""")
    private val CHANNEL_51_REGEX = Regex("""\b5\.1\b""")
    private val CHANNEL_STEREO_REGEX = Regex("""\b(?:stereo|2\.0)\b""", RegexOption.IGNORE_CASE)
    private val CHANNEL_MONO_REGEX = Regex("""\b(?:mono|1\.0)\b""", RegexOption.IGNORE_CASE)
    private val SDH_REGEX = Regex("""\b(?:sdh|hearing\s+impaired)\b""", RegexOption.IGNORE_CASE)
    private val CC_REGEX = Regex("""\b(?:cc|closed\s+captions?)\b""", RegexOption.IGNORE_CASE)
    private val FORCED_REGEX = Regex("""\bforced\b""", RegexOption.IGNORE_CASE)
    private val SIGNS_REGEX = Regex("""\bsigns\b""", RegexOption.IGNORE_CASE)
    private val COMMENTARY_REGEX = Regex("""\bcommentary\b""", RegexOption.IGNORE_CASE)
    private val SEPARATORS_REGEX = Regex("""[\s\-·|,()\[\]/+&]+""")

    fun formatDuration(totalSeconds: Long): String {
        val safe = totalSeconds.coerceAtLeast(0L)
        val hours = safe / 3600L
        val minutes = (safe % 3600L) / 60L
        val secs = safe % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, secs)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, secs)
        }
    }

    fun formatRemaining(positionSeconds: Long, durationSeconds: Long): String {
        if (durationSeconds <= 0L) return "--:--"
        val remaining = (durationSeconds - positionSeconds).coerceAtLeast(0L)
        return "-${formatDuration(remaining)}"
    }

    fun formatRuntime(durationSeconds: Long): String? {
        if (durationSeconds <= 0L) return null
        val totalMinutes = ((durationSeconds + 30L) / 60L).coerceAtLeast(1L)
        val hours = totalMinutes / 60L
        val mins = totalMinutes % 60L
        return when {
            hours > 0L && mins > 0L -> "${hours}h ${mins}m"
            hours > 0L -> "${hours}h"
            else -> "${mins}m"
        }
    }

    fun formatEndsAt(
        positionSeconds: Long,
        durationSeconds: Long,
        nowEpochMs: Long,
        is24Hour: Boolean,
        zoneId: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
        playbackRate: Float = 1.0f,
    ): String? {
        if (durationSeconds <= 0L) return null
        val remainingSec = (durationSeconds - positionSeconds.coerceAtLeast(0L)).coerceAtLeast(0L)
        val safeRate = if (playbackRate.isFinite() && playbackRate > 0f) playbackRate else 1.0f
        val effectiveRemainingSec = (remainingSec.toDouble() / safeRate.toDouble()).roundToLong().coerceAtLeast(0L)
        val endInstant = Instant.ofEpochMilli(nowEpochMs + effectiveRemainingSec * 1_000L)
        val pattern = if (is24Hour) "HH:mm" else "h:mm a"
        val formatted = DateTimeFormatter.ofPattern(pattern, locale)
            .withZone(zoneId)
            .format(endInstant)
        return "Ends at $formatted"
    }

    fun primaryTitle(nowPlaying: TvNowPlaying): String {
        if (nowPlaying.isEpisode && !nowPlaying.seriesName.isNullOrBlank()) {
            return nowPlaying.seriesName
        }
        return nowPlaying.name.ifBlank { "Now playing" }
    }

    fun secondarySubtitle(nowPlaying: TvNowPlaying): String? {
        if (nowPlaying.isEpisode) {
            val code = buildList {
                nowPlaying.seasonNumber?.let { add(String.format(Locale.US, "S%02d", it)) }
                nowPlaying.episodeNumber?.let { add(String.format(Locale.US, "E%02d", it)) }
            }.joinToString(" · ")
            val epName = nowPlaying.name.takeIf { it.isNotBlank() && !nowPlaying.seriesName.isNullOrBlank() }
            return when {
                code.isNotEmpty() && epName != null -> "$code — $epName"
                code.isNotEmpty() -> code
                epName != null -> epName
                else -> nowPlaying.year?.toString()
            }
        }
        return nowPlaying.year?.toString()
    }

    fun heroMetaLine(nowPlaying: TvNowPlaying, durationSeconds: Long): String? {
        val parts = buildList {
            nowPlaying.year?.takeIf { it > 0 }?.let { add(it.toString()) }
            formatRuntime(durationSeconds)?.let { add(it) }
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    fun miniBarTitle(nowPlaying: TvNowPlaying): String {
        if (nowPlaying.isEpisode && !nowPlaying.seriesName.isNullOrBlank()) {
            val code = buildList {
                nowPlaying.seasonNumber?.let { add(String.format(Locale.US, "S%02d", it)) }
                nowPlaying.episodeNumber?.let { add(String.format(Locale.US, "E%02d", it)) }
            }.joinToString(" ")
            return if (code.isNotEmpty()) "${nowPlaying.seriesName} · $code" else nowPlaying.seriesName
        }
        return nowPlaying.name.ifBlank { "Now playing" }
    }

    private fun resolvedLanguageName(code: String?): String {
        val clean = code?.trim().orEmpty()
        if (clean.isEmpty() || clean.equals("und", ignoreCase = true) || clean.equals("unknown", ignoreCase = true)) {
            return ""
        }
        return WatchPlayerHelpers.displayLanguageName(clean)
    }

    private fun extractCleanBaseTitle(displayTitle: String, noiseRegex: Regex): String {
        val stripped = noiseRegex.replace(displayTitle, " ")
        val tokens = stripped.split(SEPARATORS_REGEX).filter { it.isNotBlank() }
        if (tokens.isEmpty()) return ""
        val first = tokens.first()
        if (first.equals("und", ignoreCase = true) || first.equals("unknown", ignoreCase = true)) {
            return ""
        }
        return tokens.take(2).joinToString(" ")
    }

    private fun channelLabel(channels: Int?, displayTitle: String): String? {
        channels?.takeIf { it > 0 }?.let { ch ->
            return when (ch) {
                1 -> "Mono"
                2 -> "Stereo"
                6 -> "5.1"
                8 -> "7.1"
                else -> "${ch}ch"
            }
        }
        return when {
            CHANNEL_71_REGEX.containsMatchIn(displayTitle) -> "7.1"
            CHANNEL_51_REGEX.containsMatchIn(displayTitle) -> "5.1"
            CHANNEL_STEREO_REGEX.containsMatchIn(displayTitle) -> "Stereo"
            CHANNEL_MONO_REGEX.containsMatchIn(displayTitle) -> "Mono"
            else -> null
        }
    }

    fun shortAudioLabel(track: TvAudioTrack): String {
        val lang = resolvedLanguageName(track.language)
            .ifEmpty { extractCleanBaseTitle(track.displayTitle, AUDIO_NOISE_REGEX) }
        val isCommentary = COMMENTARY_REGEX.containsMatchIn(track.displayTitle)
        val ch = channelLabel(track.channels, track.displayTitle)
        return when {
            lang.isNotEmpty() && isCommentary -> "$lang · Commentary"
            lang.isNotEmpty() && ch != null -> "$lang · $ch"
            lang.isNotEmpty() -> lang
            ch != null -> ch
            else -> track.displayTitle.trim().ifBlank { "Default" }
        }
    }

    fun shortSubtitleLabel(track: TvSubtitleTrack): String {
        val lang = resolvedLanguageName(track.language)
            .ifEmpty { extractCleanBaseTitle(track.displayTitle, SUBTITLE_NOISE_REGEX) }
        val variants = buildList {
            if (SDH_REGEX.containsMatchIn(track.displayTitle)) {
                add("SDH")
            } else if (CC_REGEX.containsMatchIn(track.displayTitle)) {
                add("CC")
            }
            if (FORCED_REGEX.containsMatchIn(track.displayTitle)) add("Forced")
            if (SIGNS_REGEX.containsMatchIn(track.displayTitle)) add("Signs")
            if (COMMENTARY_REGEX.containsMatchIn(track.displayTitle)) add("Commentary")
        }
        return when {
            lang.isNotEmpty() && variants.isNotEmpty() -> "$lang ${variants.joinToString(" ")}"
            lang.isNotEmpty() -> lang
            variants.isNotEmpty() -> variants.joinToString(" ")
            else -> track.displayTitle.trim().ifBlank { "Track ${track.index}" }
        }
    }

    fun activeAudioLabel(session: TvSessionResponse): String {
        val current = session.audioStreamIndex?.let { idx ->
            session.audioTracks.firstOrNull { it.index == idx }
        }
        val fallback = current
            ?: session.audioTracks.firstOrNull { it.isDefault }
            ?: session.audioTracks.firstOrNull()
        return fallback?.let { shortAudioLabel(it) } ?: "Default"
    }

    fun activeSubtitleLabel(session: TvSessionResponse): String {
        val idx = session.subtitleStreamIndex
        if (idx == null || idx < 0) return "Off"
        val track = session.subtitleTracks.firstOrNull { it.index == idx }
        return track?.let { shortSubtitleLabel(it) } ?: "Track $idx"
    }

    fun resolveSkipNavMode(
        nowPlaying: TvNowPlaying?,
        chapters: List<WatchChapter>,
    ): TvSkipNavMode {
        if (chapters.count { it.startPositionTicks >= 0L } >= 2) {
            return TvSkipNavMode.CHAPTER
        }
        return if (nowPlaying?.isEpisode == true) {
            TvSkipNavMode.EPISODE
        } else {
            TvSkipNavMode.NONE
        }
    }

    fun previousChapterTargetMs(
        chapters: List<WatchChapter>,
        positionMs: Long,
        restartThresholdMs: Long = CHAPTER_RESTART_THRESHOLD_MS,
    ): Long? {
        val sortedStarts = chapters
            .filter { it.startPositionTicks >= 0L }
            .map { WatchPlayerHelpers.ticksToMs(it.startPositionTicks) }
            .distinct()
            .sorted()
        if (sortedStarts.size < 2) return null

        val safePos = positionMs.coerceAtLeast(0L)
        val activeIdx = sortedStarts.indexOfLast { it <= safePos }
        if (activeIdx < 0) {
            return if (safePos > 0L) 0L else null
        }
        val curStart = sortedStarts[activeIdx]
        if (safePos - curStart > restartThresholdMs) {
            return curStart
        }
        return if (activeIdx > 0) sortedStarts[activeIdx - 1] else null
    }

    fun nextChapterTargetMs(
        chapters: List<WatchChapter>,
        positionMs: Long,
    ): Long? {
        val sortedStarts = chapters
            .filter { it.startPositionTicks >= 0L }
            .map { WatchPlayerHelpers.ticksToMs(it.startPositionTicks) }
            .distinct()
            .sorted()
        if (sortedStarts.size < 2) return null

        val safePos = positionMs.coerceAtLeast(0L)
        return sortedStarts.firstOrNull { it > safePos }
    }

    fun pickDownloadedSubtitleIndex(
        previousTracks: List<TvSubtitleTrack>,
        updatedTracks: List<TvSubtitleTrack>,
    ): Int? {
        if (updatedTracks.isEmpty()) return null
        val prevIndices = previousTracks.map { it.index }.toSet()
        return updatedTracks.firstOrNull { it.index !in prevIndices && it.isExternal }?.index
            ?: updatedTracks.firstOrNull { it.index !in prevIndices }?.index
            ?: updatedTracks.lastOrNull { it.isExternal }?.index
            ?: updatedTracks.lastOrNull()?.index
    }

    fun detailRouteTarget(nowPlaying: TvNowPlaying?): Pair<String, Int>? {
        val np = nowPlaying ?: return null
        val tid = np.tmdbId?.takeIf { it > 0 } ?: return null
        val mediaType = if (np.isEpisode) "tv" else "movie"
        return mediaType to tid
    }

    fun supportsCommand(session: TvSessionResponse, commandName: String): Boolean {
        if (session.supportedCommands.isEmpty()) return true
        return session.supportedCommands.any { it.equals(commandName, ignoreCase = true) }
    }

    fun isPlaybackRateSupported(session: TvSessionResponse): Boolean {
        if (session.supportedCommands.isEmpty()) return false
        return session.supportedCommands.any { it.equals("SetPlaybackRate", ignoreCase = true) }
    }

    fun isVolumeSupported(session: TvSessionResponse): Boolean {
        if (session.supportedCommands.isEmpty()) return true
        return supportsCommand(session, "VolumeUp") ||
            supportsCommand(session, "VolumeDown") ||
            supportsCommand(session, "ToggleMute") ||
            supportsCommand(session, "SetVolume")
    }

    fun formatAudioTrackMeta(track: TvAudioTrack): String? {
        val parts = buildList {
            track.codec?.takeIf { it.isNotBlank() }?.let { add(it.uppercase(Locale.US)) }
            track.channels?.takeIf { it > 0 }?.let { ch ->
                add(
                    when (ch) {
                        1 -> "Mono"
                        2 -> "Stereo"
                        6 -> "5.1"
                        8 -> "7.1"
                        else -> "${ch}ch"
                    },
                )
            }
            if (track.isDefault) add("Default")
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    fun formatSubtitleTrackMeta(track: TvSubtitleTrack): String? {
        val parts = buildList {
            track.codec?.takeIf { it.isNotBlank() }?.let { add(it.uppercase(Locale.US)) }
            if (track.isExternal) add("External")
            if (track.isDefault) add("Default")
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }
}
