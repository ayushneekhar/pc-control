package com.neekhar.pccontrol.feature.tvremote

import com.neekhar.pccontrol.core.network.ApiResult
import com.neekhar.pccontrol.feature.watch.player.WatchMediaSegment
import com.neekhar.pccontrol.feature.watch.player.WatchPlayerHelpers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvMediaControlHelpersTest {

    @Test
    fun detectsActivePlaybackSessionsAccurately() {
        val movie = TvNowPlaying(itemId = "m1", name = "Arrival", type = "Movie")
        val playing = TvSessionResponse(
            connected = true,
            isPlaying = true,
            isPaused = false,
            nowPlaying = movie,
        )
        val paused = playing.copy(isPaused = true)
        val idle = playing.copy(isPlaying = false, nowPlaying = null)
        val disconnected = playing.copy(connected = false)
        val missingItem = playing.copy(nowPlaying = null)

        assertTrue(TvMediaControlHelpers.isActivePlaybackSession(playing))
        assertTrue(TvMediaControlHelpers.isActivePlaybackSession(paused))
        assertFalse(TvMediaControlHelpers.isActivePlaybackSession(idle))
        assertFalse(TvMediaControlHelpers.isActivePlaybackSession(disconnected))
        assertFalse(TvMediaControlHelpers.isActivePlaybackSession(missingItem))
        assertFalse(TvMediaControlHelpers.isActivePlaybackSession(null))
    }

    @Test
    fun formatsEpisodeAndMovieMetadataWithArtworkFallback() {
        val episodeSession = TvSessionResponse(
            connected = true,
            sessionId = "sid-1",
            deviceName = "Lumio Arc 7",
            isPlaying = true,
            isPaused = false,
            canSeek = true,
            positionSeconds = 125.5,
            durationSeconds = 3000.0,
            runTimeTicks = WatchPlayerHelpers.msToTicks(3_000_000L),
            nowPlaying = TvNowPlaying(
                itemId = "ep-1",
                name = "Goodbye, Mrs. Selvig",
                type = "Episode",
                seriesName = "Severance",
                seasonNumber = 2,
                episodeNumber = 2,
                posterUrl = "/pc/api/jellyfin/image/ep-1/Primary",
                backdropUrl = "/pc/api/jellyfin/image/ser-1/Backdrop",
            ),
        )

        val epDisplay = TvMediaControlHelpers.buildMetadataDisplay(episodeSession)
        assertEquals("ep-1", epDisplay.mediaId)
        assertEquals("Goodbye, Mrs. Selvig", epDisplay.title)
        assertEquals("Severance · S02E02 · Lumio Arc 7", epDisplay.subtitle)
        assertEquals("Lumio Arc 7", epDisplay.deviceName)
        assertEquals(3_000_000L, epDisplay.durationMs)
        assertEquals(125_500L, epDisplay.positionMs)
        assertEquals(1.0f, epDisplay.playbackSpeed, 0.0001f)
        assertFalse(epDisplay.isPaused)
        assertTrue(epDisplay.canSeek)
        assertEquals(
            listOf("/pc/api/jellyfin/image/ser-1/Backdrop", "/pc/api/jellyfin/image/ep-1/Primary"),
            epDisplay.artworkCandidates,
        )

        // Movie formatting: title = movie name, subtitle = device name, poster fallback when no backdrop
        val movieSession = TvSessionResponse(
            connected = true,
            deviceName = "Lumio Arc 7",
            isPlaying = true,
            isPaused = true,
            canSeek = true,
            positionTicks = WatchPlayerHelpers.msToTicks(600_000L),
            durationSeconds = 9960.0,
            nowPlaying = TvNowPlaying(
                itemId = "mov-1",
                name = "Dune: Part Two",
                type = "Movie",
                posterUrl = "/pc/api/jellyfin/image/mov-1/Primary",
                backdropUrl = null,
            ),
        )
        val movDisplay = TvMediaControlHelpers.buildMetadataDisplay(movieSession)
        assertEquals("Dune: Part Two", movDisplay.title)
        assertEquals("Lumio Arc 7", movDisplay.subtitle)
        assertEquals(9_960_000L, movDisplay.durationMs)
        assertEquals(600_000L, movDisplay.positionMs)
        assertEquals(0.0f, movDisplay.playbackSpeed, 0.0001f)
        assertTrue(movDisplay.isPaused)
        assertEquals(listOf("/pc/api/jellyfin/image/mov-1/Primary"), movDisplay.artworkCandidates)

        // Unknown duration returns -1L and disables scrubber seek
        val liveUnknown = movieSession.copy(durationSeconds = 0.0, runTimeTicks = 0L)
        val liveDisplay = TvMediaControlHelpers.buildMetadataDisplay(liveUnknown)
        assertEquals(-1L, liveDisplay.durationMs)
        assertFalse(liveDisplay.canSeek)
    }

    @Test
    fun interpolatesPositionAndClampsSeekTargets() {
        // Playing at 1.0x for 12s -> +12_000ms
        assertEquals(
            72_000L,
            TvMediaControlHelpers.computeInterpolatedPositionMs(
                basePositionMs = 60_000L,
                baseElapsedRealtimeMs = 1_000L,
                nowElapsedRealtimeMs = 13_000L,
                isPaused = false,
                playbackSpeed = 1.0f,
                durationMs = 300_000L,
            ),
        )

        // Playing at 1.5x for 10s -> +15_000ms
        assertEquals(
            75_000L,
            TvMediaControlHelpers.computeInterpolatedPositionMs(
                basePositionMs = 60_000L,
                baseElapsedRealtimeMs = 1_000L,
                nowElapsedRealtimeMs = 11_000L,
                isPaused = false,
                playbackSpeed = 1.5f,
                durationMs = 300_000L,
            ),
        )

        // Paused stays frozen
        assertEquals(
            60_000L,
            TvMediaControlHelpers.computeInterpolatedPositionMs(
                basePositionMs = 60_000L,
                baseElapsedRealtimeMs = 1_000L,
                nowElapsedRealtimeMs = 50_000L,
                isPaused = true,
                playbackSpeed = 0.0f,
                durationMs = 300_000L,
            ),
        )

        // Clamped to duration upper bound
        assertEquals(
            300_000L,
            TvMediaControlHelpers.computeInterpolatedPositionMs(
                basePositionMs = 295_000L,
                baseElapsedRealtimeMs = 1_000L,
                nowElapsedRealtimeMs = 20_000L,
                isPaused = false,
                playbackSpeed = 1.0f,
                durationMs = 300_000L,
            ),
        )

        // Relative seek clamping
        assertEquals(0L, TvMediaControlHelpers.computeRelativeSeekTargetMs(4_000L, -10_000L, 300_000L))
        assertEquals(300_000L, TvMediaControlHelpers.computeRelativeSeekTargetMs(295_000L, 10_000L, 300_000L))
        assertEquals(70_000L, TvMediaControlHelpers.computeRelativeSeekTargetMs(60_000L, 10_000L, 300_000L))
    }

    @Test
    fun resolvesActiveSegmentAndNextBoundaryDelay() {
        val intro = WatchMediaSegment(
            type = "Intro",
            startTicks = WatchPlayerHelpers.msToTicks(30_000L),
            endTicks = WatchPlayerHelpers.msToTicks(90_000L),
        )
        val outro = WatchMediaSegment(
            type = "Outro",
            startTicks = WatchPlayerHelpers.msToTicks(2_400_000L),
            endTicks = WatchPlayerHelpers.msToTicks(2_500_000L),
        )
        val session = TvSessionResponse(
            connected = true,
            isPlaying = true,
            isPaused = false,
            canSeek = true,
            durationSeconds = 2500.0,
            nowPlaying = TvNowPlaying(itemId = "ep-1", name = "Pilot", type = "Episode"),
            segments = listOf(intro, outro),
        )

        // Before intro
        assertNull(TvMediaControlHelpers.resolveActiveSegment(session, 10_000L))
        assertEquals(20_150L, TvMediaControlHelpers.nextSegmentBoundaryDelayMs(session, 10_000L, 1.0f))

        // Inside intro at 2.0x -> 30s media remaining = 15s wall time + 150ms cushion
        val active = TvMediaControlHelpers.resolveActiveSegment(session, 60_000L)
        assertNotNull(active)
        assertEquals("Intro", active?.type)
        assertEquals(15_150L, TvMediaControlHelpers.nextSegmentBoundaryDelayMs(session, 60_000L, 2.0f))

        // Paused -> no boundary wake scheduled
        assertNull(TvMediaControlHelpers.nextSegmentBoundaryDelayMs(session.copy(isPaused = true), 60_000L, 0.0f))

        // Past all segments -> null
        assertNull(TvMediaControlHelpers.nextSegmentBoundaryDelayMs(session, 2_500_000L, 1.0f))
    }

    @Test
    fun adaptsBackgroundPollIntervalAndDismissalKey() {
        assertEquals(
            TvMediaControlHelpers.POLL_AWAITING_START_MS,
            TvMediaControlHelpers.computePollIntervalMs(
                isInteractive = true,
                isPaused = false,
                awaitingStart = true,
                consecutiveErrors = 0,
            ),
        )
        assertEquals(
            TvMediaControlHelpers.POLL_INTERACTIVE_PLAYING_MS,
            TvMediaControlHelpers.computePollIntervalMs(
                isInteractive = true,
                isPaused = false,
                awaitingStart = false,
                consecutiveErrors = 0,
            ),
        )
        assertEquals(
            TvMediaControlHelpers.POLL_INTERACTIVE_PAUSED_MS,
            TvMediaControlHelpers.computePollIntervalMs(
                isInteractive = true,
                isPaused = true,
                awaitingStart = false,
                consecutiveErrors = 0,
            ),
        )
        assertEquals(
            TvMediaControlHelpers.POLL_SCREEN_OFF_MS,
            TvMediaControlHelpers.computePollIntervalMs(
                isInteractive = false,
                isPaused = false,
                awaitingStart = false,
                consecutiveErrors = 0,
            ),
        )
        // Error backoff caps at POLL_ERROR_MAX_MS (30s)
        assertEquals(
            24_000L,
            TvMediaControlHelpers.computePollIntervalMs(
                isInteractive = true,
                isPaused = false,
                awaitingStart = false,
                consecutiveErrors = 1,
            ),
        )
        assertEquals(
            TvMediaControlHelpers.POLL_ERROR_MAX_MS,
            TvMediaControlHelpers.computePollIntervalMs(
                isInteractive = true,
                isPaused = false,
                awaitingStart = false,
                consecutiveErrors = 5,
            ),
        )

        val playing = TvSessionResponse(
            connected = true,
            isPlaying = true,
            nowPlaying = TvNowPlaying(itemId = "item-abc", name = "Severance"),
        )
        assertEquals("item-abc", TvMediaControlHelpers.sessionDismissalKey(playing))
        assertNull(TvMediaControlHelpers.sessionDismissalKey(playing.copy(isPlaying = false)))
    }

    @Test
    fun allowsCommandDispatchWithKnownTargetWhenSessionIsNull() {
        val playing = TvSessionResponse(connected = true, isPlaying = true, isPaused = false)
        val paused = playing.copy(isPaused = true)

        assertTrue(TvMediaControlHelpers.canDispatchCommand(playing, null, null))
        assertTrue(TvMediaControlHelpers.canDispatchCommand(null, "sid-1", null))
        assertTrue(TvMediaControlHelpers.canDispatchCommand(null, null, "Lumio Arc 7"))
        assertFalse(TvMediaControlHelpers.canDispatchCommand(null, null, null))
        assertFalse(TvMediaControlHelpers.canDispatchCommand(null, "  ", ""))

        assertEquals("Pause", TvMediaControlHelpers.resolvePlayPauseCommand(null, wantPaused = true))
        assertEquals("Unpause", TvMediaControlHelpers.resolvePlayPauseCommand(null, wantPaused = false))
        assertEquals("PlayPause", TvMediaControlHelpers.resolvePlayPauseCommand(null, wantPaused = null))
        assertEquals("Pause", TvMediaControlHelpers.resolvePlayPauseCommand(playing, wantPaused = null))
        assertEquals("Unpause", TvMediaControlHelpers.resolvePlayPauseCommand(paused, wantPaused = null))
    }

    @Test
    fun retriesCommandOnceAfterEvictOnTransportAndGatewayErrors() = runBlocking {
        // 1. Transport error (statusCode == 0) triggers evict + backoff + single retry -> succeeds
        var evictCount = 0
        val delays = mutableListOf<Long>()
        val attemptIndices = mutableListOf<Int>()
        val recovered = TvMediaControlHelpers.executeCommandWithRetry(
            backoffMs = TvMediaControlHelpers.COMMAND_RETRY_BACKOFF_MS,
            evictConnections = { evictCount++ },
            delayFn = { delays += it },
        ) { idx ->
            attemptIndices += idx
            if (idx == 0) {
                ApiResult.Error(statusCode = 0, message = "http2: received GOAWAY")
            } else {
                ApiResult.Success(TvCommandResponse(ok = true, command = "Pause"))
            }
        }
        assertTrue(recovered is ApiResult.Success)
        assertEquals(1, evictCount)
        assertEquals(listOf(TvMediaControlHelpers.COMMAND_RETRY_BACKOFF_MS), delays)
        assertEquals(listOf(0, 1), attemptIndices)

        // 2. Proxy 502 error also retries once after evict
        var gwEvicts = 0
        var gwAttempts = 0
        val gwResult = TvMediaControlHelpers.executeCommandWithRetry(
            backoffMs = 250L,
            evictConnections = { gwEvicts++ },
            delayFn = {},
        ) {
            gwAttempts++
            ApiResult.Error(statusCode = 502, message = "Bad Gateway")
        }
        assertTrue(gwResult is ApiResult.Error)
        assertEquals(502, (gwResult as ApiResult.Error).statusCode)
        assertEquals(1, gwEvicts)
        assertEquals(2, gwAttempts)

        // 3. Client 404 error does NOT evict or retry
        var clientEvicts = 0
        var clientAttempts = 0
        val clientErr = TvMediaControlHelpers.executeCommandWithRetry(
            backoffMs = 250L,
            evictConnections = { clientEvicts++ },
            delayFn = {},
        ) {
            clientAttempts++
            ApiResult.Error(statusCode = 404, message = "Session ended")
        }
        assertTrue(clientErr is ApiResult.Error)
        assertEquals(404, (clientErr as ApiResult.Error).statusCode)
        assertEquals(0, clientEvicts)
        assertEquals(1, clientAttempts)
    }

    @Test
    fun detectsScreenOffEvictionThresholdAndFastVolumeResync() {
        assertFalse(
            TvMediaControlHelpers.shouldEvictIdleConnectionsOnScreenOn(
                lastScreenOffElapsedMs = 0L,
                nowElapsedMs = 60_000L,
            ),
        )
        assertFalse(
            TvMediaControlHelpers.shouldEvictIdleConnectionsOnScreenOn(
                lastScreenOffElapsedMs = 10_000L,
                nowElapsedMs = 10_000L + TvMediaControlHelpers.SCREEN_OFF_EVICT_THRESHOLD_MS - 1L,
            ),
        )
        assertTrue(
            TvMediaControlHelpers.shouldEvictIdleConnectionsOnScreenOn(
                lastScreenOffElapsedMs = 10_000L,
                nowElapsedMs = 10_000L + TvMediaControlHelpers.SCREEN_OFF_EVICT_THRESHOLD_MS,
            ),
        )
        assertEquals(250L, TvRemoteViewModel.VOLUME_RESYNC_DELAY_MS)
    }
}
