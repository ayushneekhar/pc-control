package com.neekhar.pccontrol.feature.tvremote

import com.neekhar.pccontrol.core.network.ApiResult
import com.neekhar.pccontrol.feature.watch.player.WatchMediaSegment
import com.neekhar.pccontrol.feature.watch.player.WatchPlayerHelpers
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.roundToLong

/**
 * Presentation snapshot derived from a [TvSessionResponse] for the native Android
 * `MediaSession` metadata, `PlaybackState`, and `Notification.MediaStyle` card.
 */
data class TvMediaMetadataDisplay(
    val mediaId: String,
    val title: String,
    val subtitle: String,
    val deviceName: String,
    val durationMs: Long,
    val positionMs: Long,
    val playbackSpeed: Float,
    val isPaused: Boolean,
    val canSeek: Boolean,
    val artworkCandidates: List<String>,
) {
    /** Metadata signature (excluding ticking position) used to avoid unnecessary notification reposts. */
    val notificationContentKey: String
        get() = "$mediaId|$title|$subtitle|$deviceName|$durationMs|$isPaused|$canSeek"
}

/**
 * Pure JVM helper logic for [TvMediaControlService] and [TvMediaControlController]:
 * metadata formatting, live position interpolation, seek clamping, intro/outro segment
 * detection, and adaptive background polling cadence.
 */
object TvMediaControlHelpers {
    const val REWIND_STEP_SECONDS: Double = -10.0
    const val FORWARD_STEP_SECONDS: Double = 10.0
    const val REWIND_STEP_MS: Long = -10_000L
    const val FORWARD_STEP_MS: Long = 10_000L

    const val POLL_INTERACTIVE_PLAYING_MS: Long = 12_000L
    const val POLL_INTERACTIVE_PAUSED_MS: Long = 15_000L
    const val POLL_SCREEN_OFF_MS: Long = 30_000L
    const val POLL_AWAITING_START_MS: Long = 1_500L
    const val POLL_ERROR_MAX_MS: Long = 30_000L
    const val AWAITING_START_GRACE_MS: Long = 25_000L
    const val UNREACHABLE_TIMEOUT_MS: Long = 120_000L
    const val SEEK_LOCK_MS: Long = 1_500L
    const val POST_COMMAND_RESYNC_MS: Long = 500L
    const val VIEWMODEL_SSE_FRESH_MS: Long = 20_000L
    const val COMMAND_RETRY_BACKOFF_MS: Long = 250L
    const val WAKELOCK_TIMEOUT_MS: Long = 12_000L
    const val BACKGROUND_COMMAND_TIMEOUT_MS: Long = 4_500L
    const val BACKGROUND_POLL_TIMEOUT_MS: Long = 6_000L
    const val SCREEN_OFF_EVICT_THRESHOLD_MS: Long = 15_000L

    private val SKIPPABLE_TYPES = setOf("intro", "recap", "outro", "preview", "commercial")

    fun isActivePlaybackSession(session: TvSessionResponse?): Boolean {
        return session != null && session.connected && session.isPlaying && session.nowPlaying != null
    }

    /**
     * Stable key identifying a playing item so user notification dismissals suppress only
     * the dismissed item and automatically clear when a new movie/episode starts.
     */
    fun sessionDismissalKey(session: TvSessionResponse?): String? {
        if (!isActivePlaybackSession(session)) return null
        val itemId = session?.nowPlaying?.itemId?.trim().orEmpty()
        if (itemId.isNotEmpty()) return itemId
        val name = session?.nowPlaying?.name?.trim().orEmpty()
        return name.takeIf { it.isNotEmpty() }
    }

    fun resolveDurationMs(session: TvSessionResponse): Long {
        val fromTicks = WatchPlayerHelpers.ticksToMs(session.runTimeTicks)
        if (fromTicks > 0L) return fromTicks
        if (session.durationSeconds.isFinite() && session.durationSeconds > 0.0) {
            return (session.durationSeconds * 1_000.0).roundToLong().coerceAtLeast(0L)
        }
        return -1L
    }

    fun resolvePositionMs(session: TvSessionResponse, durationMs: Long = resolveDurationMs(session)): Long {
        val rawMs = when {
            session.positionSeconds.isFinite() && session.positionSeconds > 0.0 ->
                (session.positionSeconds * 1_000.0).roundToLong()
            session.positionTicks > 0L ->
                WatchPlayerHelpers.ticksToMs(session.positionTicks)
            else -> 0L
        }
        return clampSeekTargetMs(rawMs, durationMs)
    }

    fun resolvePlaybackSpeed(session: TvSessionResponse): Float {
        if (session.isPaused) return 0.0f
        val rate = session.playbackRate
        return if (rate != null && rate.isFinite() && rate > 0f) rate else 1.0f
    }

    fun buildMetadataDisplay(
        session: TvSessionResponse,
        positionOverrideMs: Long? = null,
    ): TvMediaMetadataDisplay {
        val nowPlaying = session.nowPlaying
        val deviceLabel = session.deviceName.trim().ifBlank { "TV" }
        val durationMs = resolveDurationMs(session)
        val positionMs = if (positionOverrideMs != null) {
            clampSeekTargetMs(positionOverrideMs, durationMs)
        } else {
            resolvePositionMs(session, durationMs)
        }
        val playbackSpeed = resolvePlaybackSpeed(session)

        if (nowPlaying == null) {
            return TvMediaMetadataDisplay(
                mediaId = session.sessionId.orEmpty(),
                title = "Starting playback…",
                subtitle = deviceLabel,
                deviceName = deviceLabel,
                durationMs = -1L,
                positionMs = 0L,
                playbackSpeed = 0.0f,
                isPaused = false,
                canSeek = false,
                artworkCandidates = emptyList(),
            )
        }

        val title: String
        val subtitle: String
        if (nowPlaying.isEpisode) {
            val epName = nowPlaying.name.trim()
            val seriesName = nowPlaying.seriesName?.trim().orEmpty()
            val epCode = formatEpisodeCode(nowPlaying.seasonNumber, nowPlaying.episodeNumber)
            title = when {
                epName.isNotEmpty() -> epName
                seriesName.isNotEmpty() -> seriesName
                else -> "Now playing"
            }
            subtitle = buildList {
                if (epName.isNotEmpty() && seriesName.isNotEmpty()) add(seriesName)
                if (epCode != null) add(epCode)
                add(deviceLabel)
            }.joinToString(" · ")
        } else {
            title = nowPlaying.name.trim().ifBlank { "Now playing" }
            subtitle = deviceLabel
        }

        // Prefer wide 16:9 backdrop for Android 13–15 landscape lockscreen media cards, with poster fallback
        val artworkCandidates = listOfNotNull(
            nowPlaying.backdropUrl?.trim()?.takeIf { it.isNotEmpty() },
            nowPlaying.posterUrl?.trim()?.takeIf { it.isNotEmpty() },
        ).distinct()

        return TvMediaMetadataDisplay(
            mediaId = nowPlaying.itemId.trim().ifBlank { title },
            title = title,
            subtitle = subtitle,
            deviceName = deviceLabel,
            durationMs = durationMs,
            positionMs = positionMs,
            playbackSpeed = playbackSpeed,
            isPaused = session.isPaused,
            canSeek = session.canSeek && durationMs > 0L,
            artworkCandidates = artworkCandidates,
        )
    }

    fun formatEpisodeCode(seasonNumber: Int?, episodeNumber: Int?): String? {
        val s = seasonNumber?.takeIf { it >= 0 }
        val e = episodeNumber?.takeIf { it >= 0 }
        return when {
            s != null && e != null -> String.format(Locale.US, "S%02dE%02d", s, e)
            s != null -> String.format(Locale.US, "S%02d", s)
            e != null -> String.format(Locale.US, "E%02d", e)
            else -> null
        }
    }

    fun clampSeekTargetMs(targetMs: Long, durationMs: Long): Long {
        val nonNeg = targetMs.coerceAtLeast(0L)
        return if (durationMs > 0L) nonNeg.coerceAtMost(durationMs) else nonNeg
    }

    fun computeRelativeSeekTargetMs(
        currentPositionMs: Long,
        deltaMs: Long,
        durationMs: Long,
    ): Long {
        return clampSeekTargetMs(currentPositionMs + deltaMs, durationMs)
    }

    fun computeInterpolatedPositionMs(
        basePositionMs: Long,
        baseElapsedRealtimeMs: Long,
        nowElapsedRealtimeMs: Long,
        isPaused: Boolean,
        playbackSpeed: Float,
        durationMs: Long,
    ): Long {
        val safeBase = clampSeekTargetMs(basePositionMs, durationMs)
        if (isPaused || playbackSpeed <= 0f || !playbackSpeed.isFinite()) {
            return safeBase
        }
        val elapsedMs = (nowElapsedRealtimeMs - baseElapsedRealtimeMs).coerceAtLeast(0L)
        val advancedMs = (elapsedMs.toDouble() * playbackSpeed.toDouble()).roundToLong()
        return clampSeekTargetMs(safeBase + advancedMs, durationMs)
    }

    fun resolveActiveSegment(
        session: TvSessionResponse?,
        positionMs: Long,
    ): WatchMediaSegment? {
        if (session == null || !isActivePlaybackSession(session) || !session.canSeek) return null
        return WatchPlayerHelpers.activeSegment(session.segments, positionMs)
    }

    /**
     * Computes the delay in wall-clock milliseconds until the next skippable segment
     * boundary (`startMs` or `endMs`) so the lockscreen "Skip Intro / Skip Credits" action
     * appears and clears right on time without extra network polling.
     */
    fun nextSegmentBoundaryDelayMs(
        session: TvSessionResponse?,
        positionMs: Long,
        playbackSpeed: Float,
    ): Long? {
        if (session == null || !isActivePlaybackSession(session) || session.isPaused || !session.canSeek) {
            return null
        }
        if (session.segments.isEmpty() || !playbackSpeed.isFinite() || playbackSpeed <= 0f) {
            return null
        }
        val nextBoundaryMs = session.segments
            .asSequence()
            .filter { seg ->
                seg.type.trim().lowercase(Locale.US) in SKIPPABLE_TYPES && seg.endMs > seg.startMs
            }
            .flatMap { seg -> sequenceOf(seg.startMs, seg.endMs) }
            .filter { boundary -> boundary > positionMs }
            .minOrNull()
            ?: return null

        val mediaDeltaMs = (nextBoundaryMs - positionMs).coerceAtLeast(0L)
        // Add small 150ms cushion so positionMs is cleanly past the boundary when checked
        return ((mediaDeltaMs.toDouble() / playbackSpeed.toDouble()).roundToLong() + 150L)
            .coerceAtLeast(250L)
    }

    fun computePollIntervalMs(
        isInteractive: Boolean,
        isPaused: Boolean,
        awaitingStart: Boolean,
        consecutiveErrors: Int,
    ): Long {
        if (awaitingStart && consecutiveErrors == 0) {
            return POLL_AWAITING_START_MS
        }
        val base = when {
            !isInteractive -> POLL_SCREEN_OFF_MS
            isPaused -> POLL_INTERACTIVE_PAUSED_MS
            else -> POLL_INTERACTIVE_PLAYING_MS
        }
        if (consecutiveErrors <= 0) return base
        val backoff = (base * (1L shl consecutiveErrors.coerceAtMost(2)))
        return backoff.coerceAtMost(POLL_ERROR_MAX_MS)
    }

    /**
     * Returns true when a lock-screen or notification command can be dispatched — either because
     * an active [session] is cached or because a target [targetSessionId] / [targetDeviceName]
     * is already known from startup / earlier syncs.
     */
    fun canDispatchCommand(
        session: TvSessionResponse?,
        targetSessionId: String?,
        targetDeviceName: String?,
    ): Boolean {
        return session != null ||
            !targetSessionId.isNullOrBlank() ||
            !targetDeviceName.isNullOrBlank()
    }

    /**
     * Resolves the Jellyfin transport command name for Play/Pause actions, supporting both
     * explicit `MediaSession.Callback` (`onPlay` / `onPause`) and notification toggle intents
     * even when [currentSession] has not yet been populated.
     */
    fun resolvePlayPauseCommand(
        currentSession: TvSessionResponse?,
        wantPaused: Boolean?,
    ): String = when {
        wantPaused == true -> "Pause"
        wantPaused == false -> "Unpause"
        currentSession != null -> if (currentSession.isPaused) "Unpause" else "Pause"
        else -> "PlayPause"
    }

    /**
     * Returns true when a command failed with a transport/timeout/proxy error where evicting
     * stale pooled HTTP/2 sockets and retrying once on a fresh connection can recover cleanly.
     */
    fun isRetryableCommandError(result: ApiResult<*>): Boolean {
        return result is ApiResult.Error && (
            result.statusCode == 0 ||
                result.statusCode == 502 ||
                result.statusCode == 503 ||
                result.statusCode == 504
            )
    }

    /**
     * Executes a lock-screen TV remote command with a single evict-and-retry on transport or
     * gateway errors (`statusCode == 0`, `502`, `503`, `504`). Client errors (`4xx`) are
     * returned immediately without retrying.
     */
    suspend fun <T> executeCommandWithRetry(
        backoffMs: Long = COMMAND_RETRY_BACKOFF_MS,
        evictConnections: () -> Unit,
        delayFn: suspend (Long) -> Unit = { delay(it) },
        attempt: suspend (attemptIndex: Int) -> ApiResult<T>,
    ): ApiResult<T> {
        val first = attempt(0)
        if (!isRetryableCommandError(first)) {
            return first
        }
        evictConnections()
        if (backoffMs > 0L) {
            delayFn(backoffMs)
        }
        return attempt(1)
    }

    /**
     * Returns true when the screen has been off long enough that idle pooled HTTP/2 sockets
     * (e.g. Tailscale Serve) are likely half-open / stale and should be evicted on wake.
     */
    fun shouldEvictIdleConnectionsOnScreenOn(
        lastScreenOffElapsedMs: Long,
        nowElapsedMs: Long,
    ): Boolean {
        return lastScreenOffElapsedMs > 0L &&
            (nowElapsedMs - lastScreenOffElapsedMs) >= SCREEN_OFF_EVICT_THRESHOLD_MS
    }
}
