package com.neekhar.pccontrol.feature.tvremote

import com.neekhar.pccontrol.feature.watch.player.WatchChapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.Locale

class TvRemoteFormattersTest {

    @Test
    fun formatsDurationRemainingAndRuntime() {
        assertEquals("00:00", TvRemoteFormatters.formatDuration(0))
        assertEquals("05:09", TvRemoteFormatters.formatDuration(309))
        assertEquals("01:12:34", TvRemoteFormatters.formatDuration(4354))
        assertEquals("-42:10", TvRemoteFormatters.formatRemaining(100, 2630))
        assertEquals("-00:00", TvRemoteFormatters.formatRemaining(500, 400))
        assertEquals("--:--", TvRemoteFormatters.formatRemaining(10, 0))

        assertNull(TvRemoteFormatters.formatRuntime(0))
        assertEquals("1m", TvRemoteFormatters.formatRuntime(20))
        assertEquals("48m", TvRemoteFormatters.formatRuntime(48 * 60L))
        assertEquals("2h", TvRemoteFormatters.formatRuntime(120 * 60L))
        assertEquals("2h 46m", TvRemoteFormatters.formatRuntime((2 * 60 + 46) * 60L))
    }

    @Test
    fun formatsEndsAtIn12And24HourWithSpeedScaling() {
        // 2026-11-30 00:30:00 UTC
        val nowMs = ZonedDateTime.of(2026, 11, 30, 0, 30, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()

        // 84 minutes remaining -> 01:54 AM / 01:54
        assertEquals(
            "Ends at 1:54 AM",
            TvRemoteFormatters.formatEndsAt(
                positionSeconds = 16 * 60L,
                durationSeconds = 100 * 60L,
                nowEpochMs = nowMs,
                is24Hour = false,
                zoneId = ZoneOffset.UTC,
                locale = Locale.US,
            ),
        )
        assertEquals(
            "Ends at 01:54",
            TvRemoteFormatters.formatEndsAt(
                positionSeconds = 16 * 60L,
                durationSeconds = 100 * 60L,
                nowEpochMs = nowMs,
                is24Hour = true,
                zoneId = ZoneOffset.UTC,
                locale = Locale.US,
            ),
        )

        // 60 minutes remaining at 1.5x -> 40 minutes wall time -> 01:10
        assertEquals(
            "Ends at 01:10",
            TvRemoteFormatters.formatEndsAt(
                positionSeconds = 0L,
                durationSeconds = 60 * 60L,
                nowEpochMs = nowMs,
                is24Hour = true,
                zoneId = ZoneOffset.UTC,
                locale = Locale.US,
                playbackRate = 1.5f,
            ),
        )

        // Midnight rollover: 23:45 + 30m -> 00:15 / 12:15 AM
        val lateMs = ZonedDateTime.of(2026, 11, 30, 23, 45, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()
        assertEquals(
            "Ends at 12:15 AM",
            TvRemoteFormatters.formatEndsAt(
                positionSeconds = 0L,
                durationSeconds = 30 * 60L,
                nowEpochMs = lateMs,
                is24Hour = false,
                zoneId = ZoneOffset.UTC,
                locale = Locale.US,
            ),
        )

        // Zero duration returns null
        assertNull(
            TvRemoteFormatters.formatEndsAt(
                positionSeconds = 10L,
                durationSeconds = 0L,
                nowEpochMs = nowMs,
                is24Hour = false,
                zoneId = ZoneOffset.UTC,
                locale = Locale.US,
            ),
        )
    }

    @Test
    fun formatsMovieAndEpisodeTitlesAndDetailTargets() {
        val movie = TvNowPlaying(
            itemId = "0123456789abcdef0123456789abcdef",
            name = "Dune: Part Two",
            type = "Movie",
            year = 2024,
            tmdbId = 693134,
        )
        assertEquals("Dune: Part Two", TvRemoteFormatters.primaryTitle(movie))
        assertEquals("2024", TvRemoteFormatters.secondarySubtitle(movie))
        assertEquals("2024 · 2h 46m", TvRemoteFormatters.heroMetaLine(movie, 9960L))
        assertEquals("Dune: Part Two", TvRemoteFormatters.miniBarTitle(movie))
        assertEquals("movie" to 693134, TvRemoteFormatters.detailRouteTarget(movie))

        val ep = TvNowPlaying(
            itemId = "11112222333344445555666677778888",
            name = "Ozymandias",
            type = "Episode",
            seriesId = "fedcba9876543210fedcba9876543210",
            seriesName = "Breaking Bad",
            seasonNumber = 5,
            episodeNumber = 14,
            year = 2013,
            tmdbId = 1396,
        )
        assertEquals("Breaking Bad", TvRemoteFormatters.primaryTitle(ep))
        assertEquals("S05 · E14 — Ozymandias", TvRemoteFormatters.secondarySubtitle(ep))
        assertEquals("Breaking Bad · S05 E14", TvRemoteFormatters.miniBarTitle(ep))
        assertEquals("tv" to 1396, TvRemoteFormatters.detailRouteTarget(ep))
        assertNull(TvRemoteFormatters.detailRouteTarget(ep.copy(tmdbId = null)))
    }

    @Test
    fun shortensAudioAndSubtitleChipLabelsWithoutTruncation() {
        assertEquals(
            "English · 5.1",
            TvRemoteFormatters.shortAudioLabel(
                TvAudioTrack(
                    index = 1,
                    displayTitle = "English - Dolby Digital+ 5.1 - Default",
                    language = "eng",
                    codec = "eac3",
                    channels = 6,
                    isDefault = true,
                ),
            ),
        )
        assertEquals(
            "English · 7.1",
            TvRemoteFormatters.shortAudioLabel(
                TvAudioTrack(
                    index = 2,
                    displayTitle = "English - TrueHD 7.1 Atmos",
                    language = "eng",
                    codec = "truehd",
                    channels = 8,
                ),
            ),
        )
        assertEquals(
            "Hindi · Stereo",
            TvRemoteFormatters.shortAudioLabel(
                TvAudioTrack(
                    index = 3,
                    displayTitle = "Hindi Stereo",
                ),
            ),
        )
        assertEquals(
            "English · Commentary",
            TvRemoteFormatters.shortAudioLabel(
                TvAudioTrack(
                    index = 4,
                    displayTitle = "Director Commentary - English - AAC Stereo",
                    language = "eng",
                    channels = 2,
                ),
            ),
        )

        assertEquals(
            "English SDH",
            TvRemoteFormatters.shortSubtitleLabel(
                TvSubtitleTrack(
                    index = 10,
                    displayTitle = "English - SDH - SRT - External",
                    language = "eng",
                    codec = "subrip",
                    isExternal = true,
                ),
            ),
        )
        assertEquals(
            "English Forced",
            TvRemoteFormatters.shortSubtitleLabel(
                TvSubtitleTrack(
                    index = 11,
                    displayTitle = "English - Forced - PGSSUB",
                    language = "eng",
                    codec = "pgssub",
                ),
            ),
        )
        assertEquals(
            "Japanese Signs",
            TvRemoteFormatters.shortSubtitleLabel(
                TvSubtitleTrack(
                    index = 12,
                    displayTitle = "Japanese - Signs & Songs - ASS",
                    language = "jpn",
                    codec = "ass",
                ),
            ),
        )
        assertEquals(
            "English CC",
            TvRemoteFormatters.shortSubtitleLabel(
                TvSubtitleTrack(
                    index = 13,
                    displayTitle = "English (CC) - External",
                    language = "eng",
                ),
            ),
        )
        assertEquals(
            "English",
            TvRemoteFormatters.shortSubtitleLabel(
                TvSubtitleTrack(
                    index = 14,
                    displayTitle = "English SRT",
                ),
            ),
        )

        val session = TvSessionResponse(
            connected = true,
            isPlaying = true,
            audioStreamIndex = 2,
            subtitleStreamIndex = -1,
            audioTracks = listOf(
                TvAudioTrack(index = 1, displayTitle = "English - EAC3 5.1", language = "eng", channels = 6, isDefault = true),
                TvAudioTrack(index = 2, displayTitle = "Hindi Stereo", language = "hin", channels = 2),
            ),
            subtitleTracks = listOf(
                TvSubtitleTrack(index = 3, displayTitle = "English - SDH - SRT", language = "eng"),
            ),
            supportedCommands = listOf("VolumeUp", "ToggleMute"),
        )
        assertEquals("Hindi · Stereo", TvRemoteFormatters.activeAudioLabel(session))
        assertEquals("Off", TvRemoteFormatters.activeSubtitleLabel(session))
        assertEquals("English SDH", TvRemoteFormatters.activeSubtitleLabel(session.copy(subtitleStreamIndex = 3)))
        assertTrue(TvRemoteFormatters.isVolumeSupported(session))
        assertTrue(TvRemoteFormatters.supportsCommand(session, "volumeup"))
        assertFalse(TvRemoteFormatters.supportsCommand(session, "SetVolume"))
        assertFalse(TvRemoteFormatters.isPlaybackRateSupported(session))
        assertFalse(TvRemoteFormatters.isPlaybackRateSupported(session.copy(supportedCommands = emptyList())))
        assertTrue(
            TvRemoteFormatters.isPlaybackRateSupported(
                session.copy(supportedCommands = listOf("VolumeUp", "setplaybackrate")),
            ),
        )
    }

    @Test
    fun resolvesSkipNavModeAndChapterNavigation() {
        val movie = TvNowPlaying(itemId = "m1", name = "Arrival", type = "Movie")
        val episode = TvNowPlaying(itemId = "e1", name = "Pilot", type = "Episode", seriesName = "Dark")
        val singleChapter = listOf(WatchChapter(name = "Start", startPositionTicks = 0L))
        val chapters = listOf(
            // Deliberately unsorted to verify sorting
            WatchChapter(name = "Act II", startPositionTicks = 6_000_000_000L), // 600s
            WatchChapter(name = "Prologue", startPositionTicks = 0L), // 0s
            WatchChapter(name = "Finale", startPositionTicks = 18_000_000_000L), // 1800s
        )

        // Movies hide prev/next without chapters, episodes keep episode prev/next, chapters override both
        assertEquals(TvSkipNavMode.NONE, TvRemoteFormatters.resolveSkipNavMode(movie, emptyList()))
        assertEquals(TvSkipNavMode.NONE, TvRemoteFormatters.resolveSkipNavMode(movie, singleChapter))
        assertEquals(TvSkipNavMode.CHAPTER, TvRemoteFormatters.resolveSkipNavMode(movie, chapters))
        assertEquals(TvSkipNavMode.EPISODE, TvRemoteFormatters.resolveSkipNavMode(episode, emptyList()))
        assertEquals(TvSkipNavMode.CHAPTER, TvRemoteFormatters.resolveSkipNavMode(episode, chapters))

        // Previous chapter navigation (3s restart threshold)
        assertNull(TvRemoteFormatters.previousChapterTargetMs(chapters, 1_500L))
        assertEquals(0L, TvRemoteFormatters.previousChapterTargetMs(chapters, 10_000L))
        assertEquals(0L, TvRemoteFormatters.previousChapterTargetMs(chapters, 602_000L)) // within 3s of ch 1 -> jump to ch 0
        assertEquals(600_000L, TvRemoteFormatters.previousChapterTargetMs(chapters, 610_000L)) // >3s into ch 1 -> restart ch 1
        assertEquals(600_000L, TvRemoteFormatters.previousChapterTargetMs(chapters, 1_801_000L)) // within 3s of ch 2 -> jump to ch 1

        // Next chapter navigation
        assertEquals(600_000L, TvRemoteFormatters.nextChapterTargetMs(chapters, 0L))
        assertEquals(600_000L, TvRemoteFormatters.nextChapterTargetMs(chapters, 599_999L))
        assertEquals(1_800_000L, TvRemoteFormatters.nextChapterTargetMs(chapters, 600_000L))
        assertNull(TvRemoteFormatters.nextChapterTargetMs(chapters, 1_800_000L))
        assertNull(TvRemoteFormatters.nextChapterTargetMs(chapters, 2_400_000L))
        assertNull(TvRemoteFormatters.nextChapterTargetMs(singleChapter, 0L))
    }

    @Test
    fun picksNewlyDownloadedSubtitleTrackIndex() {
        val before = listOf(
            TvSubtitleTrack(index = 3, displayTitle = "English SRT", isExternal = false),
        )
        val after = listOf(
            TvSubtitleTrack(index = 3, displayTitle = "English SRT", isExternal = false),
            TvSubtitleTrack(index = 4, displayTitle = "English External", isExternal = true),
        )
        assertEquals(4, TvRemoteFormatters.pickDownloadedSubtitleIndex(before, after))
        assertNull(TvRemoteFormatters.pickDownloadedSubtitleIndex(before, emptyList()))
    }
}
