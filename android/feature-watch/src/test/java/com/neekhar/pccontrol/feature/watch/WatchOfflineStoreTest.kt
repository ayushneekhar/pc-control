package com.neekhar.pccontrol.feature.watch

import com.neekhar.pccontrol.feature.watch.downloads.OfflineDownloadStatus
import com.neekhar.pccontrol.feature.watch.downloads.OfflineSubtitleTrack
import com.neekhar.pccontrol.feature.watch.downloads.OfflineWatchItem
import com.neekhar.pccontrol.feature.watch.downloads.RemoteSubtitleStreamInfo
import com.neekhar.pccontrol.feature.watch.downloads.WatchOfflineHelpers
import com.neekhar.pccontrol.feature.watch.downloads.WatchOfflineStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WatchOfflineStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createStore(): WatchOfflineStore {
        val root = tempFolder.root
        return WatchOfflineStore(
            indexFile = File(root, "watch_offline_index.json"),
            mediaRootDir = File(root, "watch_offline"),
        )
    }

    @Test
    fun `upsert persists atomically and reloads completed items with existing files`() {
        val store1 = createStore()
        val itemDir = store1.itemDir("abc123").apply { mkdirs() }
        val videoFile = File(itemDir, "movie.mp4").apply { writeBytes(ByteArray(2048)) }

        store1.upsert(
            OfflineWatchItem(
                jellyfinItemId = "abc123",
                tmdbId = 466272,
                mediaType = "movie",
                title = "Once Upon a Time",
                fileName = "movie.mp4",
                totalBytes = 2048L,
                downloadedBytes = 2048L,
                status = OfflineDownloadStatus.COMPLETED,
                localVideoPath = videoFile.absolutePath,
                subtitles = listOf(
                    OfflineSubtitleTrack(
                        index = 3,
                        language = "eng",
                        displayTitle = "English",
                        localFileName = "sub_3_eng.vtt",
                    ),
                ),
                runtimeTicks = 96_000_000_000L,
                addedAtMs = 1000L,
                completedAtMs = 2000L,
            ),
        )

        val store2 = createStore()
        val loaded = store2.get("abc123")
        assertNotNull(loaded)
        assertEquals("Once Upon a Time", loaded!!.title)
        assertEquals(OfflineDownloadStatus.COMPLETED, loaded.status)
        assertEquals(2048L, loaded.downloadedBytes)
        assertEquals(1, loaded.subtitles.size)
        assertEquals(1, store2.completedCount())
        assertEquals(2048L, store2.totalStorageBytes())
        assertNotNull(store2.findByTmdb(466272, "movie"))
    }

    @Test
    fun `resume position marks dirty and clears after sync`() {
        val store = createStore()
        val itemDir = store.itemDir("ep1").apply { mkdirs() }
        val videoFile = File(itemDir, "ep1.mkv").apply { writeBytes(ByteArray(1024)) }

        store.upsert(
            OfflineWatchItem(
                jellyfinItemId = "ep1",
                tmdbId = 95480,
                mediaType = "episode",
                title = "Slow Horses",
                subtitle = "S1 · E1",
                status = OfflineDownloadStatus.COMPLETED,
                localVideoPath = videoFile.absolutePath,
                runtimeTicks = 30_000_000_000L,
            ),
        )

        store.updateResumePosition("ep1", positionTicks = 15_000_000_000L, runtimeTicks = 30_000_000_000L)
        val dirty = store.dirtyResumeItems()
        assertEquals(1, dirty.size)
        assertEquals(15_000_000_000L, dirty[0].resumePositionTicks)
        assertEquals(0.5f, dirty[0].resumeProgressFraction, 0.001f)

        store.markResumeSynced("ep1")
        assertTrue(store.dirtyResumeItems().isEmpty())
        assertFalse(store.get("ep1")!!.resumeDirty)
    }

    @Test
    fun `remove deletes item folder and recoverInterrupted pauses active downloads`() {
        val store = createStore()
        val itemDir = store.itemDir("dl1").apply { mkdirs() }
        File(itemDir, "partial.mp4").writeBytes(ByteArray(512))

        store.upsert(
            OfflineWatchItem(
                jellyfinItemId = "dl1",
                title = "Downloading Movie",
                status = OfflineDownloadStatus.DOWNLOADING,
                downloadedBytes = 512L,
                totalBytes = 1024L,
                localVideoPath = File(itemDir, "partial.mp4").absolutePath,
            ),
        )

        store.recoverInterruptedOnStartup()
        assertEquals(OfflineDownloadStatus.PAUSED, store.get("dl1")!!.status)

        assertTrue(store.remove("dl1"))
        assertNull(store.get("dl1"))
        assertFalse(itemDir.exists())
    }

    @Test
    fun `helper formatters produce clean human-readable strings`() {
        assertEquals("0 B", WatchOfflineHelpers.formatBytes(0L))
        assertEquals("512 KB", WatchOfflineHelpers.formatBytes(512L * 1024L))
        assertEquals("250 MB", WatchOfflineHelpers.formatBytes(250L * 1024L * 1024L))
        assertEquals("2.5 GB", WatchOfflineHelpers.formatBytes((2.5 * 1024 * 1024 * 1024).toLong()))
        assertEquals("12.5 MB/s", WatchOfflineHelpers.formatSpeed((12.5 * 1024 * 1024).toLong()))
        assertEquals(
            "2.0 GB downloaded · 3 titles",
            WatchOfflineHelpers.formatStorageSummary(2L * 1024L * 1024L * 1024L, 3),
        )
        assertEquals(
            "500 MB downloaded · 1 title",
            WatchOfflineHelpers.formatStorageSummary(500L * 1024L * 1024L, 1),
        )
        assertEquals("Slow Horses S01E01.mkv", WatchOfflineHelpers.sanitizeFileName("Slow:Horses/S01E01?.mkv"))
    }

    @Test
    fun `planSubtitleSync selects only missing external subtitles and handles re-indexing`() {
        val serverTracks = listOf(
            RemoteSubtitleStreamInfo(
                index = 2,
                language = "eng",
                displayTitle = "English",
                codec = "subrip",
                isExternal = false,
                deliveryUrl = "/pc/api/watch/subtitles/id/ms/2.vtt",
            ),
            RemoteSubtitleStreamInfo(
                index = 3,
                language = "fra",
                displayTitle = "French",
                codec = "subrip",
                isExternal = false,
                deliveryUrl = "/pc/api/watch/subtitles/id/ms/3.vtt",
            ),
            RemoteSubtitleStreamInfo(
                index = 4,
                language = "eng",
                displayTitle = "English - SUBRIP - External",
                codec = "srt",
                isExternal = true,
                deliveryUrl = "/pc/api/watch/subtitles/id/ms/4.vtt",
            ),
        )

        // Concrete case: downloaded before Bazarr added external eng .srt (0 saved sidecars)
        val initialPlan = WatchOfflineHelpers.planSubtitleSync(
            saved = emptyList(),
            serverTracks = serverTracks,
            existingFileNames = emptySet(),
        )
        assertTrue(initialPlan.retained.isEmpty())
        assertEquals(listOf(4), initialPlan.missingExternal.map { it.index })
        assertFalse(initialPlan.metadataChanged)

        // Once saved and present on disk, nothing is missing
        val savedExternal = OfflineSubtitleTrack(
            index = 4,
            language = "eng",
            displayTitle = "English - SUBRIP - External",
            format = "vtt",
            localFileName = "sub_4_eng.vtt",
            isExternal = true,
        )
        val syncedPlan = WatchOfflineHelpers.planSubtitleSync(
            saved = listOf(savedExternal),
            serverTracks = serverTracks,
            existingFileNames = setOf("sub_4_eng.vtt"),
        )
        assertEquals(1, syncedPlan.retained.size)
        assertTrue(syncedPlan.missingExternal.isEmpty())
        assertFalse(syncedPlan.metadataChanged)

        // If a new external Arabic subtitle shifts English from index 4 to index 5,
        // only Arabic is missing and existing English sidecar is preserved without re-downloading
        val shiftedServer = listOf(
            serverTracks[0],
            serverTracks[1],
            RemoteSubtitleStreamInfo(
                index = 4,
                language = "ara",
                displayTitle = "Arabic - SUBRIP - External",
                codec = "srt",
                isExternal = true,
                deliveryUrl = "/pc/api/watch/subtitles/id/ms/4.vtt",
            ),
            serverTracks[2].copy(index = 5, deliveryUrl = "/pc/api/watch/subtitles/id/ms/5.vtt"),
        )
        val shiftedPlan = WatchOfflineHelpers.planSubtitleSync(
            saved = listOf(savedExternal),
            serverTracks = shiftedServer,
            existingFileNames = setOf("sub_4_eng.vtt"),
        )
        assertEquals(1, shiftedPlan.retained.size)
        assertEquals(listOf("ara"), shiftedPlan.missingExternal.map { it.language })
    }

    @Test
    fun `planSubtitleSync backfills legacy isExternal metadata and prunes missing files`() {
        val legacySaved = listOf(
            OfflineSubtitleTrack(
                index = 2,
                language = "eng",
                displayTitle = "English",
                localFileName = "sub_2_eng.vtt",
                isExternal = null,
            ),
            OfflineSubtitleTrack(
                index = 4,
                language = "eng",
                displayTitle = "English - External",
                localFileName = "sub_4_deleted.vtt",
                isExternal = true,
            ),
        )
        val serverTracks = listOf(
            RemoteSubtitleStreamInfo(
                index = 2,
                language = "eng",
                displayTitle = "English",
                isExternal = false,
                deliveryUrl = "/pc/api/watch/subtitles/id/ms/2.vtt",
            ),
            RemoteSubtitleStreamInfo(
                index = 4,
                language = "eng",
                displayTitle = "English - External",
                isExternal = true,
                deliveryUrl = "/pc/api/watch/subtitles/id/ms/4.vtt",
            ),
        )
        val plan = WatchOfflineHelpers.planSubtitleSync(
            saved = legacySaved,
            serverTracks = serverTracks,
            existingFileNames = setOf("sub_2_eng.vtt"),
        )
        assertTrue(plan.metadataChanged)
        assertEquals(1, plan.retained.size)
        assertEquals(false, plan.retained[0].isExternal)
        assertEquals(listOf(4), plan.missingExternal.map { it.index })
    }

    @Test
    fun `uniqueSubtitleFileName avoids colliding filenames`() {
        val used = setOf("sub_4_eng.vtt", "sub_4_eng_2.vtt")
        assertEquals("sub_4_eng_3.vtt", WatchOfflineHelpers.uniqueSubtitleFileName(4, "eng", "vtt", used))
        assertEquals("sub_5_und.srt", WatchOfflineHelpers.uniqueSubtitleFileName(5, "", "srt", used))
    }
}
