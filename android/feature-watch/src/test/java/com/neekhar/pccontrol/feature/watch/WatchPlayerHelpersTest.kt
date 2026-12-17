package com.neekhar.pccontrol.feature.watch

import com.neekhar.pccontrol.feature.watch.player.ExoEmbeddedTextTrack
import com.neekhar.pccontrol.feature.watch.player.PlayerSubtitleEntry
import com.neekhar.pccontrol.feature.watch.player.WatchChapter
import com.neekhar.pccontrol.feature.watch.player.WatchMediaSegment
import com.neekhar.pccontrol.feature.watch.player.WatchPlayerHelpers
import com.neekhar.pccontrol.feature.watch.player.WatchQualityOption
import com.neekhar.pccontrol.feature.watch.player.WatchRemoteSubtitle
import com.neekhar.pccontrol.feature.watch.player.WatchTrickplayInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class WatchPlayerHelpersTest {

    @Test
    fun `formatTimeMs formats minutes and hours with zero padding`() {
        assertEquals("00:00", WatchPlayerHelpers.formatTimeMs(0L))
        assertEquals("00:09", WatchPlayerHelpers.formatTimeMs(9_000L))
        assertEquals("04:12", WatchPlayerHelpers.formatTimeMs(252_000L))
        assertEquals("1:05:03", WatchPlayerHelpers.formatTimeMs(3_903_000L))
    }

    @Test
    fun `tick conversions are exact`() {
        assertEquals(90_000L, WatchPlayerHelpers.ticksToMs(900_000_000L))
        assertEquals(900_000_000L, WatchPlayerHelpers.msToTicks(90_000L))
        assertEquals(0L, WatchPlayerHelpers.ticksToMs(-100L))
        assertEquals(0L, WatchPlayerHelpers.msToTicks(-5L))
    }

    @Test
    fun `next episode overlay shows in final 15 seconds or when ended unless dismissed`() {
        assertFalse(
            WatchPlayerHelpers.shouldShowNextEpisodeOverlay(
                positionMs = 100_000L,
                durationMs = 200_000L,
                isEnded = false,
                hasNextEpisode = true,
                dismissed = false,
            ),
        )
        assertTrue(
            WatchPlayerHelpers.shouldShowNextEpisodeOverlay(
                positionMs = 186_000L,
                durationMs = 200_000L,
                isEnded = false,
                hasNextEpisode = true,
                dismissed = false,
            ),
        )
        assertTrue(
            WatchPlayerHelpers.shouldShowNextEpisodeOverlay(
                positionMs = 200_000L,
                durationMs = 200_000L,
                isEnded = true,
                hasNextEpisode = true,
                dismissed = false,
            ),
        )
        assertFalse(
            WatchPlayerHelpers.shouldShowNextEpisodeOverlay(
                positionMs = 200_000L,
                durationMs = 200_000L,
                isEnded = true,
                hasNextEpisode = true,
                dismissed = true,
            ),
        )
        assertFalse(
            WatchPlayerHelpers.shouldShowNextEpisodeOverlay(
                positionMs = 195_000L,
                durationMs = 200_000L,
                isEnded = false,
                hasNextEpisode = false,
                dismissed = false,
            ),
        )
    }

    @Test
    fun `selectInitialQuality honors recommended id and falls back cleanly`() {
        val opts = listOf(
            WatchQualityOption(id = "original", label = "Original (Direct)", isHls = false),
            WatchQualityOption(id = "1080p", label = "1080p (8 Mbps)", isHls = true),
            WatchQualityOption(id = "720p", label = "720p (4 Mbps)", isHls = true),
        )
        assertEquals("original", WatchPlayerHelpers.selectInitialQuality(opts, "original")?.id)
        assertEquals("720p", WatchPlayerHelpers.selectInitialQuality(opts, "720p")?.id)
        assertEquals("1080p", WatchPlayerHelpers.selectInitialQuality(opts, "missing")?.id)
    }

    @Test
    fun `withAudioStreamIndex replaces or appends AudioStreamIndex param`() {
        val replaced = WatchPlayerHelpers.withAudioStreamIndex(
            "https://host/pc/api/watch/stream/id/master.m3u8?AudioStreamIndex=1&VideoCodec=h264",
            2,
        )
        assertEquals(
            "https://host/pc/api/watch/stream/id/master.m3u8?AudioStreamIndex=2&VideoCodec=h264",
            replaced,
        )
        val appended = WatchPlayerHelpers.withAudioStreamIndex(
            "https://host/pc/api/watch/stream/id/master.m3u8?VideoCodec=h264",
            3,
        )
        assertEquals(
            "https://host/pc/api/watch/stream/id/master.m3u8?VideoCodec=h264&AudioStreamIndex=3",
            appended,
        )
    }

    @Test
    fun `drag brightness and volume clamp to valid bounds`() {
        assertEquals(1.0f, WatchPlayerHelpers.computeDragBrightness(0.8f, 0.5f), 0.001f)
        assertEquals(0.05f, WatchPlayerHelpers.computeDragBrightness(0.2f, -0.5f), 0.001f)
        assertEquals(15, WatchPlayerHelpers.computeDragVolume(10, 15, 0.8f))
        assertEquals(0, WatchPlayerHelpers.computeDragVolume(3, 15, -0.8f))
    }

    @Test
    fun `isUnsupportedDirectAudioCodec detects TrueHD DTS and MLP codecs`() {
        assertTrue(WatchPlayerHelpers.isUnsupportedDirectAudioCodec("truehd"))
        assertTrue(WatchPlayerHelpers.isUnsupportedDirectAudioCodec("TrueHD"))
        assertTrue(WatchPlayerHelpers.isUnsupportedDirectAudioCodec("audio/true-hd"))
        assertTrue(WatchPlayerHelpers.isUnsupportedDirectAudioCodec("dts"))
        assertTrue(WatchPlayerHelpers.isUnsupportedDirectAudioCodec("dca"))
        assertTrue(WatchPlayerHelpers.isUnsupportedDirectAudioCodec("dtshd"))
        assertTrue(WatchPlayerHelpers.isUnsupportedDirectAudioCodec("DTS-HD MA"))
        assertTrue(WatchPlayerHelpers.isUnsupportedDirectAudioCodec("mlp"))

        assertFalse(WatchPlayerHelpers.isUnsupportedDirectAudioCodec("aac"))
        assertFalse(WatchPlayerHelpers.isUnsupportedDirectAudioCodec("ac3"))
        assertFalse(WatchPlayerHelpers.isUnsupportedDirectAudioCodec("eac3"))
        assertFalse(WatchPlayerHelpers.isUnsupportedDirectAudioCodec("opus"))
        assertFalse(WatchPlayerHelpers.isUnsupportedDirectAudioCodec("flac"))
        assertFalse(WatchPlayerHelpers.isUnsupportedDirectAudioCodec(""))
        assertFalse(WatchPlayerHelpers.isUnsupportedDirectAudioCodec(null))
    }

    @Test
    fun `selectHlsFallbackQuality prefers 1080p HLS then first HLS`() {
        val with1080 = listOf(
            WatchQualityOption(id = "original", isHls = false),
            WatchQualityOption(id = "1080p", isHls = true),
            WatchQualityOption(id = "720p", isHls = true),
        )
        assertEquals("1080p", WatchPlayerHelpers.selectHlsFallbackQuality(with1080)?.id)

        val only720 = listOf(
            WatchQualityOption(id = "original", isHls = false),
            WatchQualityOption(id = "720p", isHls = true),
        )
        assertEquals("720p", WatchPlayerHelpers.selectHlsFallbackQuality(only720)?.id)
    }

    @Test
    fun `subtitlesToAttach never attaches embedded HTTP subtitles in Direct Play or HLS startup`() {
        val embedded = PlayerSubtitleEntry(
            id = "sub:2",
            label = "English (MKV)",
            language = "eng",
            uri = "https://host/pc/api/watch/subtitles/abc/ms/2.vtt",
            isExternal = false,
            isDefault = true,
        )
        val external = PlayerSubtitleEntry(
            id = "sub:5",
            label = "English (External)",
            language = "eng",
            uri = "https://host/pc/api/watch/subtitles/abc/ms/5.vtt",
            isExternal = true,
        )
        val offlineLocal = PlayerSubtitleEntry(
            id = "sub:6",
            label = "English (Offline)",
            language = "eng",
            uri = "file:///data/user/0/app/files/sub_6_eng.vtt",
            isExternal = false,
        )
        val all = listOf(embedded, external, offlineLocal)

        // Direct Play: only external & file:// tracks are attached; embedded MKV is demuxed natively
        val directAttached = WatchPlayerHelpers.subtitlesToAttach(all, isHls = false, hlsAttachedSubtitleId = null)
        assertEquals(listOf("sub:5", "sub:6"), directAttached.map { it.id })

        // HLS initial load: only external & file:// tracks attached (no eager ffmpeg extraction)
        val hlsInitial = WatchPlayerHelpers.subtitlesToAttach(all, isHls = true, hlsAttachedSubtitleId = null)
        assertEquals(listOf("sub:5", "sub:6"), hlsInitial.map { it.id })

        // HLS after user explicitly picks embedded subtitle sub:2: attaches sub:2 on demand
        val hlsOnDemand = WatchPlayerHelpers.subtitlesToAttach(all, isHls = true, hlsAttachedSubtitleId = "sub:2")
        assertEquals(listOf("sub:2", "sub:5", "sub:6"), hlsOnDemand.map { it.id })
    }

    @Test
    fun `languagesMatch compares ISO-639-1 and ISO-639-2 codes`() {
        assertTrue(WatchPlayerHelpers.languagesMatch("en", "eng"))
        assertTrue(WatchPlayerHelpers.languagesMatch("ENG", "en"))
        assertTrue(WatchPlayerHelpers.languagesMatch("ja", "jpn"))
        assertFalse(WatchPlayerHelpers.languagesMatch("en", "es"))
        assertFalse(WatchPlayerHelpers.languagesMatch("", "eng"))
        assertFalse(WatchPlayerHelpers.languagesMatch(null, "eng"))
    }

    @Test
    fun `activeSegment matches half-open interval and ignores invalid or unknown segments`() {
        val intro = WatchMediaSegment(
            type = "Intro",
            startTicks = 5_000_000_000L, // 500_000 ms
            endTicks = 5_600_000_000L,   // 560_000 ms
        )
        val outro = WatchMediaSegment(
            type = "Outro",
            startTicks = 31_700_000_000L, // 3_170_000 ms
            endTicks = 32_300_000_000L,   // 3_230_000 ms
        )
        val invalidZeroLen = WatchMediaSegment(type = "Recap", startTicks = 100_000L, endTicks = 100_000L)
        val unknownType = WatchMediaSegment(type = "Chapter", startTicks = 0L, endTicks = 1_000_000_000L)
        val segments = listOf(invalidZeroLen, unknownType, intro, outro)

        assertNull(WatchPlayerHelpers.activeSegment(segments, -1L))
        assertNull(WatchPlayerHelpers.activeSegment(segments, 499_999L))
        assertEquals(intro, WatchPlayerHelpers.activeSegment(segments, 500_000L))
        assertEquals(intro, WatchPlayerHelpers.activeSegment(segments, 530_000L))
        // Exactly at endMs must NOT match so skipping to endMs dismisses the button immediately
        assertNull(WatchPlayerHelpers.activeSegment(segments, 560_000L))
        assertEquals(outro, WatchPlayerHelpers.activeSegment(segments, 3_170_000L))
        assertNull(WatchPlayerHelpers.activeSegment(segments, 3_230_000L))
    }

    @Test
    fun `segmentButtonLabel maps every Jellyfin segment type cleanly`() {
        assertEquals("Skip Intro", WatchPlayerHelpers.segmentButtonLabel("Intro"))
        assertEquals("Skip Intro", WatchPlayerHelpers.segmentButtonLabel("intro"))
        assertEquals("Skip Recap", WatchPlayerHelpers.segmentButtonLabel("Recap"))
        assertEquals("Skip Credits", WatchPlayerHelpers.segmentButtonLabel("Outro"))
        assertEquals("Next Episode", WatchPlayerHelpers.segmentButtonLabel("Outro", hasNextEpisode = true))
        assertEquals("Skip Preview", WatchPlayerHelpers.segmentButtonLabel("Preview"))
        assertEquals("Skip Ad", WatchPlayerHelpers.segmentButtonLabel("Commercial"))
        assertEquals("Skip", WatchPlayerHelpers.segmentButtonLabel("Other"))
    }

    @Test
    fun `shouldShowNextEpisodeOverlay triggers during Outro segment unless dismissed`() {
        assertTrue(
            WatchPlayerHelpers.shouldShowNextEpisodeOverlay(
                positionMs = 1_000_000L,
                durationMs = 3_000_000L,
                isEnded = false,
                hasNextEpisode = true,
                dismissed = false,
                inOutroSegment = true,
            ),
        )
        assertFalse(
            WatchPlayerHelpers.shouldShowNextEpisodeOverlay(
                positionMs = 1_000_000L,
                durationMs = 3_000_000L,
                isEnded = false,
                hasNextEpisode = true,
                dismissed = true,
                inOutroSegment = true,
            ),
        )
        assertFalse(
            WatchPlayerHelpers.shouldShowNextEpisodeOverlay(
                positionMs = 1_000_000L,
                durationMs = 3_000_000L,
                isEnded = false,
                hasNextEpisode = false,
                dismissed = false,
                inOutroSegment = true,
            ),
        )
    }

    @Test
    fun `trickplayFrameForPosition computes tile index row col and edge cases accurately`() {
        val tp = WatchTrickplayInfo(
            width = 320,
            height = 160,
            tileWidth = 10,
            tileHeight = 10,
            thumbnailCount = 323,
            intervalMs = 10_000L,
            tileUrlTemplate = "https://host.ts.net/pc/api/watch/trickplay/abc/320/{tileIndex}.jpg?mediaSourceId=abc",
        )

        // 0ms -> frame 0, tile 0, row 0, col 0
        val f0 = WatchPlayerHelpers.trickplayFrameForPosition(tp, 0L)
        assertNotNull(f0)
        assertEquals(0, f0!!.frameIndex)
        assertEquals(0, f0.tileIndex)
        assertEquals(0, f0.row)
        assertEquals(0, f0.col)
        assertEquals("https://host.ts.net/pc/api/watch/trickplay/abc/320/0.jpg?mediaSourceId=abc", f0.tileUrl)

        // Multi-tile boundary: frame 99 (990_000 ms) -> tile 0, row 9, col 9
        val f99 = WatchPlayerHelpers.trickplayFrameForPosition(tp, 990_000L)
        assertNotNull(f99)
        assertEquals(99, f99!!.frameIndex)
        assertEquals(0, f99.tileIndex)
        assertEquals(9, f99.row)
        assertEquals(9, f99.col)
        assertEquals("https://host.ts.net/pc/api/watch/trickplay/abc/320/0.jpg?mediaSourceId=abc", f99.tileUrl)

        // Multi-tile boundary: frame 100 (1_000_000 ms) -> tile 1, row 0, col 0
        val f100 = WatchPlayerHelpers.trickplayFrameForPosition(tp, 1_000_000L)
        assertNotNull(f100)
        assertEquals(100, f100!!.frameIndex)
        assertEquals(1, f100.tileIndex)
        assertEquals(0, f100.row)
        assertEquals(0, f100.col)
        assertEquals("https://host.ts.net/pc/api/watch/trickplay/abc/320/1.jpg?mediaSourceId=abc", f100.tileUrl)

        // Beyond duration clamps cleanly to last frame (322 -> tile 3, row 2, col 2)
        val fLast = WatchPlayerHelpers.trickplayFrameForPosition(tp, 99_999_000L)
        assertNotNull(fLast)
        assertEquals(322, fLast!!.frameIndex)
        assertEquals(3, fLast.tileIndex)
        assertEquals(2, fLast.row)
        assertEquals(2, fLast.col)
        assertEquals("https://host.ts.net/pc/api/watch/trickplay/abc/320/3.jpg?mediaSourceId=abc", fLast.tileUrl)

        // Negative position clamps to frame 0
        val fNeg = WatchPlayerHelpers.trickplayFrameForPosition(tp, -5_000L)
        assertEquals(0, fNeg!!.frameIndex)

        // Invalid trickplay metadata returns null
        assertNull(WatchPlayerHelpers.trickplayFrameForPosition(tp.copy(thumbnailCount = 0), 10_000L))
        assertNull(WatchPlayerHelpers.trickplayFrameForPosition(tp.copy(intervalMs = 0L), 10_000L))
        assertNull(WatchPlayerHelpers.trickplayFrameForPosition(tp.copy(tileUrlTemplate = ""), 10_000L))
    }

    @Test
    fun `activeChapterTitle selects latest chapter at or before position`() {
        val chapters = listOf(
            WatchChapter(name = "Cold Open", startPositionTicks = 0L),
            WatchChapter(name = "Title Sequence", startPositionTicks = 3_000_000_000L), // 300s
            WatchChapter(name = "Act I", startPositionTicks = 4_000_000_000L),          // 400s
        )
        assertEquals("Cold Open", WatchPlayerHelpers.activeChapterTitle(chapters, 120_000L))
        assertEquals("Title Sequence", WatchPlayerHelpers.activeChapterTitle(chapters, 300_000L))
        assertEquals("Act I", WatchPlayerHelpers.activeChapterTitle(chapters, 550_000L))
        assertNull(WatchPlayerHelpers.activeChapterTitle(emptyList(), 100_000L))

        assertEquals(0, WatchPlayerHelpers.activeChapterIndex(chapters, 0L))
        assertEquals(0, WatchPlayerHelpers.activeChapterIndex(chapters, 299_999L))
        assertEquals(1, WatchPlayerHelpers.activeChapterIndex(chapters, 300_000L))
        assertEquals(2, WatchPlayerHelpers.activeChapterIndex(chapters, 550_000L))
        assertEquals(-1, WatchPlayerHelpers.activeChapterIndex(emptyList(), 100_000L))
    }

    @Test
    fun `formatSubtitleMeta formats format provider downloads and rating concisely`() {
        val sub = WatchRemoteSubtitle(
            id = "sub1",
            name = "Movie.2024.1080p",
            format = "srt",
            providerName = "OpenSubtitles",
            downloadCount = 1_500,
            communityRating = 8.7,
            isHashMatch = true,
        )
        assertEquals(
            "SRT · OpenSubtitles · 1.5k dl · ★ 8.7",
            WatchPlayerHelpers.formatSubtitleMeta(sub),
        )
        val minimal = WatchRemoteSubtitle(id = "sub2", format = "ass", downloadCount = 42)
        assertEquals("ASS · 42 dl", WatchPlayerHelpers.formatSubtitleMeta(minimal))
    }

    @Test
    fun `languagesMatch handles ISO-639-2B bibliographic codes and region tags`() {
        assertTrue(WatchPlayerHelpers.languagesMatch("fre", "fra"))
        assertTrue(WatchPlayerHelpers.languagesMatch("fre", "fr"))
        assertTrue(WatchPlayerHelpers.languagesMatch("ger", "de"))
        assertTrue(WatchPlayerHelpers.languagesMatch("en-US", "eng"))
        assertFalse(WatchPlayerHelpers.languagesMatch("und", "und"))
        assertFalse(WatchPlayerHelpers.languagesMatch("und", "eng"))
    }

    @Test
    fun `formatEmbeddedSubtitleLabel builds clean human readable labels`() {
        assertEquals("English", WatchPlayerHelpers.formatEmbeddedSubtitleLabel("eng", null, false, 1))
        assertEquals("French", WatchPlayerHelpers.formatEmbeddedSubtitleLabel("fra", null, false, 2))
        assertEquals("French", WatchPlayerHelpers.formatEmbeddedSubtitleLabel("fre", null, false, 2))
        assertEquals("English · SDH", WatchPlayerHelpers.formatEmbeddedSubtitleLabel("eng", "SDH", false, 1))
        assertEquals("English (SDH)", WatchPlayerHelpers.formatEmbeddedSubtitleLabel("eng", "English (SDH)", false, 1))
        assertEquals("English (Forced)", WatchPlayerHelpers.formatEmbeddedSubtitleLabel("eng", null, true, 1))
        assertEquals("English · Forced", WatchPlayerHelpers.formatEmbeddedSubtitleLabel("eng", "Forced", true, 1))
        assertEquals("Subtitle 3", WatchPlayerHelpers.formatEmbeddedSubtitleLabel("und", null, false, 3))
    }

    @Test
    fun `matchesAttachedSubtitleId matches exact and prefixed Media3 ids without collisions`() {
        assertTrue(WatchPlayerHelpers.matchesAttachedSubtitleId("sub:4", "sub:4"))
        assertTrue(WatchPlayerHelpers.matchesAttachedSubtitleId("1:sub:4", "sub:4"))
        assertTrue(WatchPlayerHelpers.matchesAttachedSubtitleId("0/sub:4", "sub:4"))
        assertFalse(WatchPlayerHelpers.matchesAttachedSubtitleId("sub:14", "sub:4"))
        assertFalse(WatchPlayerHelpers.matchesAttachedSubtitleId("4", "sub:4"))
        assertFalse(WatchPlayerHelpers.matchesAttachedSubtitleId(null, "sub:4"))
    }

    @Test
    fun `mergeOfflineSubtitles exposes embedded tracks when no sidecars exist`() {
        val embedded = listOf(
            ExoEmbeddedTextTrack(groupIndex = 0, trackIndex = 0, formatId = "3", language = "eng", isDefault = true),
            ExoEmbeddedTextTrack(groupIndex = 1, trackIndex = 0, formatId = "4", language = "fra"),
        )
        val merged = WatchPlayerHelpers.mergeOfflineSubtitles(emptyList(), embedded)
        assertEquals(2, merged.size)
        assertEquals("exo:0:0", merged[0].id)
        assertEquals("English", merged[0].label)
        assertEquals(0, merged[0].exoEmbeddedGroupIndex)
        assertTrue(merged[0].isDefault)
        assertFalse(merged[0].isExternal)
        assertEquals("", merged[0].uri)

        assertEquals("exo:1:0", merged[1].id)
        assertEquals("French", merged[1].label)
        assertEquals(1, merged[1].exoEmbeddedGroupIndex)

        // Embedded ExoPlayer tracks must never be attached as SubtitleConfiguration sidecars
        assertTrue(WatchPlayerHelpers.subtitlesToAttach(merged, isHls = false, hlsAttachedSubtitleId = null).isEmpty())
    }

    @Test
    fun `mergeOfflineSubtitles keeps external sidecars alongside embedded tracks and disambiguates labels`() {
        val externalSidecar = PlayerSubtitleEntry(
            id = "sub:4",
            label = "English",
            language = "eng",
            uri = "file:///offline/sub_4_eng.vtt",
            isExternal = true,
            isServerExternal = true,
        )
        val embedded = listOf(
            ExoEmbeddedTextTrack(groupIndex = 0, trackIndex = 0, formatId = "2", language = "eng"),
            ExoEmbeddedTextTrack(groupIndex = 1, trackIndex = 0, formatId = "3", language = "fra"),
        )
        val merged = WatchPlayerHelpers.mergeOfflineSubtitles(listOf(externalSidecar), embedded)
        assertEquals(3, merged.size)
        assertEquals(listOf("sub:4", "exo:0:0", "exo:1:0"), merged.map { it.id })
        assertEquals(listOf("English", "English (Embedded)", "French"), merged.map { it.label })
    }

    @Test
    fun `mergeOfflineSubtitles deduplicates legacy non-external sidecars against embedded tracks`() {
        val legacySidecars = listOf(
            PlayerSubtitleEntry(
                id = "sub:2",
                label = "English",
                language = "eng",
                uri = "file:///offline/sub_2_eng.vtt",
                isExternal = true,
                isServerExternal = null,
            ),
            PlayerSubtitleEntry(
                id = "sub:3",
                label = "French",
                language = "fra",
                uri = "file:///offline/sub_3_fra.vtt",
                isExternal = true,
                isServerExternal = false,
            ),
        )
        val embedded = listOf(
            ExoEmbeddedTextTrack(groupIndex = 0, trackIndex = 0, language = "en"),
            ExoEmbeddedTextTrack(groupIndex = 1, trackIndex = 0, language = "en", isForced = true),
            ExoEmbeddedTextTrack(groupIndex = 2, trackIndex = 0, language = "fre"),
        )
        val merged = WatchPlayerHelpers.mergeOfflineSubtitles(legacySidecars, embedded)
        assertEquals(listOf("sub:2", "sub:3", "exo:1:0"), merged.map { it.id })
        assertEquals(listOf("English", "French", "English (Forced)"), merged.map { it.label })
    }

    @Test
    fun `computeWheelVolume adjusts media volume up on negative delta and down on positive delta`() {
        assertEquals(8, WatchPlayerHelpers.computeWheelVolume(currentVolume = 7, maxVolume = 15, scrollDeltaY = -1f))
        assertEquals(6, WatchPlayerHelpers.computeWheelVolume(currentVolume = 7, maxVolume = 15, scrollDeltaY = 1f))
        assertEquals(15, WatchPlayerHelpers.computeWheelVolume(currentVolume = 15, maxVolume = 15, scrollDeltaY = -1f))
        assertEquals(0, WatchPlayerHelpers.computeWheelVolume(currentVolume = 0, maxVolume = 15, scrollDeltaY = 1f))
        assertEquals(7, WatchPlayerHelpers.computeWheelVolume(currentVolume = 7, maxVolume = 15, scrollDeltaY = 0f))
        assertEquals(0, WatchPlayerHelpers.computeWheelVolume(currentVolume = 5, maxVolume = 0, scrollDeltaY = -1f))
        // Samsung 150-step Sound Assistant scales step proportionally (~10)
        assertEquals(80, WatchPlayerHelpers.computeWheelVolume(currentVolume = 70, maxVolume = 150, scrollDeltaY = -1f))
    }

    @Test
    fun `computeHoverScrubPositionMs maps pointer x to clamped duration`() {
        assertEquals(0L, WatchPlayerHelpers.computeHoverScrubPositionMs(-20f, 400f, 120_000L))
        assertEquals(60_000L, WatchPlayerHelpers.computeHoverScrubPositionMs(200f, 400f, 120_000L))
        assertEquals(120_000L, WatchPlayerHelpers.computeHoverScrubPositionMs(500f, 400f, 120_000L))
        assertEquals(0L, WatchPlayerHelpers.computeHoverScrubPositionMs(100f, 0f, 120_000L))
        assertEquals(0L, WatchPlayerHelpers.computeHoverScrubPositionMs(100f, 400f, 0L))
    }

    @Test
    fun `subtitle sync helpers format ms offsets and compute heard-it-now delta`() {
        assertEquals("0.0s (0 ms)", WatchPlayerHelpers.formatSubtitleOffsetMs(0L))
        assertEquals("+1.50s (+1500 ms)", WatchPlayerHelpers.formatSubtitleOffsetMs(1_500L))
        assertEquals("-0.35s (-350 ms)", WatchPlayerHelpers.formatSubtitleOffsetMs(-350L))
        assertEquals("0.0s", WatchPlayerHelpers.formatSubtitleOffsetShort(0L))
        assertEquals("+1.5s", WatchPlayerHelpers.formatSubtitleOffsetShort(1_500L))
        assertEquals("-0.35s", WatchPlayerHelpers.formatSubtitleOffsetShort(-350L))

        // Dialogue heard at 10s, subtitle appeared at 13.5s -> shift -3500ms earlier
        assertEquals(-3_500L, WatchPlayerHelpers.computeHeardItNowOffsetMs(10_000L, 13_500L))
        // Dialogue heard at 15s, subtitle appeared at 12s -> shift +3000ms later
        assertEquals(3_000L, WatchPlayerHelpers.computeHeardItNowOffsetMs(15_000L, 12_000L))
    }

    @Test
    fun `withSubtitleQueryParams appends and replaces offsetMs and cacheBust cleanly`() {
        val base = "https://host/pc/api/watch/subtitles/item1/ms1/3.vtt"
        assertEquals(base, WatchPlayerHelpers.withSubtitleQueryParams(base, 0L, 0L))
        assertEquals(
            "$base?offsetMs=-1200&v=99",
            WatchPlayerHelpers.withSubtitleQueryParams(base, -1200L, 99L),
        )
        assertEquals(
            "$base?offsetMs=500&v=101",
            WatchPlayerHelpers.withSubtitleQueryParams("$base?offsetMs=-1200&v=99", 500L, 101L),
        )
        assertEquals(
            "file:///offline/sub.vtt",
            WatchPlayerHelpers.withSubtitleQueryParams("file:///offline/sub.vtt", 500L, 101L),
        )
        assertEquals(
            "file:/data/user/0/offline/sub.vtt",
            WatchPlayerHelpers.withSubtitleQueryParams("file:/data/user/0/offline/sub.vtt", 500L, 101L),
        )
    }

    @Test
    fun `isLocalFileUri detects single-slash and triple-slash file URIs case-insensitively`() {
        assertTrue(WatchPlayerHelpers.isLocalFileUri("file:/data/foo.vtt"))
        assertTrue(WatchPlayerHelpers.isLocalFileUri("file:///data/foo.vtt"))
        assertTrue(WatchPlayerHelpers.isLocalFileUri("FILE:/data/foo.vtt"))
        assertTrue(WatchPlayerHelpers.isLocalFileUri("  FILE:///data/foo.vtt  "))
        assertFalse(WatchPlayerHelpers.isLocalFileUri("https://example.com/sub.vtt"))
        assertFalse(WatchPlayerHelpers.isLocalFileUri("http://example.com/sub.vtt"))
        assertFalse(WatchPlayerHelpers.isLocalFileUri(""))
        assertFalse(WatchPlayerHelpers.isLocalFileUri("   "))
        assertFalse(WatchPlayerHelpers.isLocalFileUri(null))
    }

    @Test
    fun `toLocalFileUri emits canonical triple-slash URI and round-trips special characters`() {
        val tricky = File("/data/user/0/My Movie (2024)/sub [eng+cc] #1 100% caf\u00e9.vtt")
        val canonical = WatchPlayerHelpers.toLocalFileUri(tricky)
        assertTrue("Expected canonical file:/// URI, got: $canonical", canonical.startsWith("file:///"))
        assertTrue(WatchPlayerHelpers.isLocalFileUri(canonical))
        assertEquals(tricky.absolutePath, WatchPlayerHelpers.resolveLocalFile(canonical).absolutePath)

        // Legacy single-slash URI produced by File.toURI().toString()
        val legacy = tricky.toURI().toString()
        assertTrue(WatchPlayerHelpers.isLocalFileUri(legacy))
        assertEquals(tricky.absolutePath, WatchPlayerHelpers.resolveLocalFile(legacy).absolutePath)

        // Fallback for unescaped spaces in file: URI
        val unescapedTriple = "file:///data/user/0/My Movie/sub 1+2.vtt"
        assertEquals("/data/user/0/My Movie/sub 1+2.vtt", WatchPlayerHelpers.resolveLocalFile(unescapedTriple).path)
        val unescapedSingle = "file:/data/user/0/My Movie/sub 1+2.vtt"
        assertEquals("/data/user/0/My Movie/sub 1+2.vtt", WatchPlayerHelpers.resolveLocalFile(unescapedSingle).path)
    }

    @Test
    fun `subtitlesToAttach attaches both single-slash and triple-slash local file URIs`() {
        val tracks = listOf(
            PlayerSubtitleEntry(id = "sub:1", label = "Single Slash", language = "eng", uri = "file:/data/sub1.vtt", isExternal = false),
            PlayerSubtitleEntry(id = "sub:2", label = "Triple Slash", language = "eng", uri = "file:///data/sub2.vtt", isExternal = false),
            PlayerSubtitleEntry(id = "sub:3", label = "Remote Embedded", language = "eng", uri = "https://host/sub/3.vtt", isExternal = false),
        )
        val attached = WatchPlayerHelpers.subtitlesToAttach(tracks, isHls = false, hlsAttachedSubtitleId = null)
        assertEquals(listOf("sub:1", "sub:2"), attached.map { it.id })
    }

    @Test
    fun `subtitlesToAttach force-attaches selected embedded track when live offset is active`() {
        val tracks = listOf(
            PlayerSubtitleEntry(id = "sub:2", label = "English Embedded", language = "eng", uri = "https://host/sub/2.vtt", isExternal = false),
            PlayerSubtitleEntry(id = "sub:3", label = "English External", language = "eng", uri = "https://host/sub/3.vtt", isExternal = true),
        )
        val normalDirect = WatchPlayerHelpers.subtitlesToAttach(tracks, isHls = false, hlsAttachedSubtitleId = null)
        assertEquals(listOf("sub:3"), normalDirect.map { it.id })

        val offsetDirect = WatchPlayerHelpers.subtitlesToAttach(
            tracks = tracks,
            isHls = false,
            hlsAttachedSubtitleId = null,
            forceAttachSubtitleId = "sub:2",
        )
        assertEquals(listOf("sub:2", "sub:3"), offsetDirect.map { it.id })
    }
}
