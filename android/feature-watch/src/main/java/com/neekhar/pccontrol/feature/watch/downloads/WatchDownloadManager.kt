package com.neekhar.pccontrol.feature.watch.downloads

import com.neekhar.pccontrol.feature.watch.WatchLan
import com.neekhar.pccontrol.feature.watch.mediaSourceMatches
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Environment
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.neekhar.pccontrol.core.network.ApiResult
import com.neekhar.pccontrol.core.network.ApiTransport
import com.neekhar.pccontrol.core.network.ApiTransportManager
import com.neekhar.pccontrol.core.network.PcApiClient
import com.neekhar.pccontrol.core.storage.AppPrefs
import com.neekhar.pccontrol.feature.seerr.SeerrRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@Serializable
private data class SyncProgressBody(
    val jellyfinItemId: String,
    val mediaSourceId: String,
    val positionTicks: Long,
    val runtimeTicks: Long,
    val event: String = "stop",
    val completed: Boolean? = null,
    val isPaused: Boolean = false,
)

@Serializable
private data class SyncSubtitlesPlaybackRequest(
    val jellyfinItemId: String,
)

@Serializable
private data class SyncSubtitlesPlaybackResponse(
    val jellyfinItemId: String = "",
    val subtitleTracks: List<RemoteSubtitleStreamInfo> = emptyList(),
)

/**
 * Coordinates LAN video downloads with Tailscale fallback and subtitle downloads with HTTP Range pause/resume,
 * local atomic JSON indexing, and offline-to-Jellyfin resume position sync.
 */
class WatchDownloadManager(
    private val context: Context,
    private val api: PcApiClient,
    private val transportManager: ApiTransportManager,
    private val prefs: AppPrefs? = null,
) {
    private val appContext: Context = context.applicationContext

    private val mediaRootDir: File by lazy {
        val ext = appContext.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
        File(ext ?: appContext.filesDir, "watch_offline").apply { mkdirs() }
    }

    private val indexFile: File = File(appContext.filesDir, "watch_offline_index.json")

    val store: WatchOfflineStore by lazy {
        WatchOfflineStore(
            indexFile = indexFile,
            mediaRootDir = mediaRootDir,
            json = api.json,
            deferLoad = true,
        )
    }

    val items: StateFlow<List<OfflineWatchItem>>
        get() = store.items

    private val downloadClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val subtitleSyncClient: OkHttpClient by lazy {
        downloadClient.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlightSubtitleSyncs = ConcurrentHashMap<String, Deferred<OfflineSubtitleSyncResult?>>()

    private val activeCalls = ConcurrentHashMap<String, Call>()
    private val pausedFlags = ConcurrentHashMap<String, AtomicBoolean>()
    private val cancelledFlags = ConcurrentHashMap<String, AtomicBoolean>()
    private val lanQueue = ConcurrentHashMap<String, WatchDownloadInfoResponse>()
    private val subtitleQueueInfo = ConcurrentHashMap<String, List<WatchDownloadSubtitleInfo>>()

    private val initJob = syncScope.launch {
        runCatching {
            store.loadFromDisk()
            store.recoverInterruptedOnStartup()
        }
    }

    fun isTailscaleActive(): Boolean = transportManager.resolveTransport() == ApiTransport.TAILSCALE

    fun getItem(jellyfinItemId: String): OfflineWatchItem? = store.get(jellyfinItemId)

    fun findByTmdb(tmdbId: Int, mediaType: String): OfflineWatchItem? = store.findByTmdb(tmdbId, mediaType)

    fun totalStorageBytes(): Long = store.totalStorageBytes()

    fun completedCount(): Int = store.completedCount()

    fun watchedCompletedItems(): List<OfflineWatchItem> = store.watchedCompletedItems()

    fun watchedStorageBytes(): Long = store.watchedStorageBytes()

    fun freeUpWatchedDownloads(): Pair<Int, Long> = store.removeAllWatched()

    fun isOnUnmeteredWifi(): Boolean {
        val cm = appContext.getSystemService(ConnectivityManager::class.java) ?: return false
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        val hasWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        val notMetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        return hasWifi && notMetered
    }

    @Volatile
    private var lastSmartMaintenanceMs: Long = 0L

    /**
     * Runs Smart Downloads housekeeping:
     * 1. Auto-deletes watched completed downloads older than `smartDownloadsAutoDeleteDays` (default 3 days).
     * 2. On unmetered Wi-Fi + Tailscale, keeps the next `smartDownloadsKeepCount` (default 2)
     *    unwatched available episodes downloaded for series already present in offline downloads.
     */
    suspend fun runSmartDownloadsMaintenance(
        seerrRepository: SeerrRepository? = null,
        force: Boolean = false,
    ) {
        initJob.join()
        val snap = prefs?.awaitLoaded() ?: return
        if (!snap.smartDownloadsEnabled) return

        val now = System.currentTimeMillis()
        if (!force && (now - lastSmartMaintenanceMs) < SMART_MAINTENANCE_COOLDOWN_MS) return
        lastSmartMaintenanceMs = now

        // 1. Auto-delete watched copies older than N days
        val days = snap.smartDownloadsAutoDeleteDays
        if (days > 0) {
            val cutoff = now - (days.toLong() * 24L * 60L * 60L * 1000L)
            store.removeWatchedOlderThan(cutoff)
        }

        // 2. Keep next N unwatched episodes downloaded when on unmetered Wi-Fi + Tailscale
        if (seerrRepository == null || !isOnUnmeteredWifi() || !isTailscaleActive()) return
        val keepCount = snap.smartDownloadsKeepCount.coerceIn(1, 5)
        val profile = snap.watchDownloadProfile
        val currentItems = store.items.value
        val tvByShow = currentItems
            .filter { it.tmdbId > 0 && it.mediaType.equals("episode", ignoreCase = true) && it.seasonNumber != null && it.episodeNumber != null }
            .groupBy { it.tmdbId }

        for ((tmdbId, eps) in tvByShow) {
            val existingIds = currentItems.map { it.jellyfinItemId }.toSet()
            val unwatchedLocalCount = eps.count { !it.isWatched && (it.isCompleted || it.isActive) }
            val needed = (keepCount - unwatchedLocalCount).coerceAtLeast(0)
            if (needed <= 0) continue

            val anchor = eps.maxWithOrNull(compareBy<OfflineWatchItem>({ it.seasonNumber ?: 0 }, { it.episodeNumber ?: 0 }))
                ?: continue
            val anchorSeason = anchor.seasonNumber ?: continue
            val anchorEpisode = anchor.episodeNumber ?: continue

            val seasonRes = seerrRepository.getWatchEpisodes(tmdbId, anchorSeason)
            val candidates = if (seasonRes is ApiResult.Success) {
                seasonRes.data.episodes
                    .filter { ep ->
                        val jfId = ep.jellyfinItemId?.takeIf { it.isNotBlank() } ?: return@filter false
                        ep.available &&
                            !ep.played &&
                            ep.episodeNumber > anchorEpisode &&
                            jfId !in existingIds
                    }
                    .sortedBy { it.episodeNumber }
                    .take(needed)
            } else {
                emptyList()
            }

            for (cand in candidates) {
                val jfId = cand.jellyfinItemId ?: continue
                enqueueDownload(
                    jellyfinItemId = jfId,
                    tmdbId = tmdbId,
                    mediaType = "episode",
                    season = cand.seasonNumber,
                    episode = cand.episodeNumber,
                    profile = profile,
                )
            }
        }
    }

    suspend fun enqueueDownload(
        jellyfinItemId: String? = null,
        tmdbId: Int? = null,
        mediaType: String? = null,
        season: Int? = null,
        episode: Int? = null,
        profile: String = "original",
        mediaSourceId: String? = null,
    ): WatchDownloadEnqueueResult {
        val cleanProfile = profile.trim().lowercase().takeIf { it in setOf("original", "1080p", "720p") } ?: "original"
        val existing = jellyfinItemId?.let { store.get(it) }
            ?: if (tmdbId != null && tmdbId > 0 && !mediaType.isNullOrBlank()) {
                store.findByTmdb(tmdbId, mediaType)
            } else {
                null
            }
        if (existing != null && existing.isCompleted && File(existing.localVideoPath).isFile) {
            return WatchDownloadEnqueueResult.AlreadyDownloaded(existing)
        }

        val params = buildList {
            if (!jellyfinItemId.isNullOrBlank()) {
                add("jellyfinItemId=${URLEncoder.encode(jellyfinItemId, "UTF-8")}")
            }
            if (tmdbId != null && tmdbId > 0) add("tmdbId=$tmdbId")
            if (!mediaType.isNullOrBlank()) add("mediaType=${URLEncoder.encode(mediaType, "UTF-8")}")
            if (season != null && season >= 0) add("season=$season")
            if (episode != null && episode >= 0) add("episode=$episode")
            if (!mediaSourceId.isNullOrBlank()) {
                add("mediaSourceId=${URLEncoder.encode(mediaSourceId.trim(), "UTF-8")}")
            }
        }.joinToString("&")

        val res = api.getJson<WatchDownloadInfoResponse>(
            pathOrUrl = "/pc/api/watch/download-info?$params",
            timeoutMs = 15_000L,
            forceTailscale = true,
        )
        return when (res) {
            is ApiResult.Error -> {
                if (res.statusCode == 0 || (res.statusCode == 403 && res.rawBody?.contains("tailscaleRequired") == true)) {
                    WatchDownloadEnqueueResult.TailscaleRequired
                } else {
                    WatchDownloadEnqueueResult.Error(res.message)
                }
            }
            is ApiResult.Success -> {
                val info = res.data
                val id = info.jellyfinItemId.trim()
                if (id.isEmpty()) {
                    return WatchDownloadEnqueueResult.Error("Invalid download metadata from server.")
                }
                val already = store.get(id)
                if (already != null && already.isCompleted && File(already.localVideoPath).isFile) {
                    return WatchDownloadEnqueueResult.AlreadyDownloaded(already)
                }

                // If user selected NVENC smaller profile (1080p / 720p), start/attach to server transcode job
                var transcodeJob: WatchTranscodeJobResponse? = null
                if (cleanProfile == "1080p" || cleanProfile == "720p") {
                    val tRes = api.postJson<WatchTranscodeStartRequest, WatchTranscodeJobResponse>(
                        pathOrUrl = "/pc/api/watch/transcode",
                        body = WatchTranscodeStartRequest(
                            jellyfinItemId = id,
                            profile = cleanProfile,
                        ),
                        timeoutMs = 20_000L,
                        forceTailscale = true,
                    )
                    when (tRes) {
                        is ApiResult.Error -> {
                            if (tRes.statusCode == 0 || (tRes.statusCode == 403 && tRes.rawBody?.contains("tailscaleRequired") == true)) {
                                return WatchDownloadEnqueueResult.TailscaleRequired
                            }
                            return WatchDownloadEnqueueResult.Error(
                                tRes.message.ifBlank { "NVENC transcoder unavailable — try Original quality." },
                            )
                        }
                        is ApiResult.Success -> {
                            if (tRes.data.id.isBlank()) {
                                return WatchDownloadEnqueueResult.Error("Invalid transcode job returned by server.")
                            }
                            transcodeJob = tRes.data
                        }
                    }
                }

                val itemDir = store.itemDir(id).apply { mkdirs() }
                val rawFileName = transcodeJob?.fileName?.takeIf { it.isNotBlank() } ?: info.fileName
                val safeFile = WatchOfflineHelpers.sanitizeFileName(rawFileName, fallback = if (transcodeJob != null) "$id.mkv" else "$id.mp4")
                val videoFile = File(itemDir, safeFile)
                val existingBytes = if (videoFile.isFile) videoFile.length() else 0L

                val effectiveDownloadUrl = if (transcodeJob != null) {
                    transcodeJob.downloadUrl.ifBlank { "/pc/api/watch/transcode/${transcodeJob.id}/file" }
                } else {
                    info.downloadUrl
                }
                val effectiveMime = if (transcodeJob != null) "video/x-matroska" else info.mimeType.ifBlank { "video/mp4" }
                val effectiveTotalBytes = if (transcodeJob != null) {
                    transcodeJob.sizeBytes.coerceAtLeast(existingBytes)
                } else {
                    info.sizeBytes.coerceAtLeast(existingBytes)
                }

                if (transcodeJob == null) lanQueue[id] = info else lanQueue.remove(id)
                subtitleQueueInfo[id] = info.subtitles
                pausedFlags.remove(id)
                cancelledFlags.remove(id)

                val entry = OfflineWatchItem(
                    jellyfinItemId = id,
                    mediaSourceId = info.mediaSourceId.ifBlank { id },
                    tmdbId = info.tmdbId ?: (tmdbId ?: 0),
                    mediaType = info.mediaType.ifBlank { "movie" },
                    title = info.title.ifBlank { "Untitled" },
                    subtitle = info.subtitle,
                    seriesId = info.seriesId,
                    seasonNumber = info.seasonNumber,
                    episodeNumber = info.episodeNumber,
                    fileName = safeFile,
                    mimeType = effectiveMime,
                    downloadUrl = effectiveDownloadUrl,
                    totalBytes = effectiveTotalBytes,
                    downloadedBytes = existingBytes,
                    speedBytesPerSec = 0L,
                    status = OfflineDownloadStatus.QUEUED,
                    errorMessage = null,
                    localVideoPath = videoFile.absolutePath,
                    localPosterPath = already?.localPosterPath,
                    localStillPath = already?.localStillPath,
                    remotePosterUrl = info.posterUrl,
                    remoteStillUrl = info.stillUrl,
                    subtitles = already?.subtitles.orEmpty(),
                    pendingSubtitles = info.subtitles,
                    runtimeTicks = info.runtimeTicks,
                    resumePositionTicks = already?.resumePositionTicks ?: 0L,
                    resumeDirty = already?.resumeDirty ?: false,
                    addedAtMs = already?.addedAtMs?.takeIf { it > 0L } ?: System.currentTimeMillis(),
                    completedAtMs = null,
                    downloadProfile = cleanProfile,
                    transcodeJobId = transcodeJob?.id,
                    transcodeStatus = transcodeJob?.status,
                    transcodeProgress = transcodeJob?.progress ?: 0f,
                )
                store.upsert(entry)
                startDownloadService()
                WatchDownloadEnqueueResult.Enqueued(entry)
            }
        }
    }

    fun pauseDownload(jellyfinItemId: String) {
        pausedFlags.computeIfAbsent(jellyfinItemId) { AtomicBoolean(false) }.set(true)
        activeCalls.remove(jellyfinItemId)?.cancel()
        store.update(jellyfinItemId) { cur ->
            if (cur.status == OfflineDownloadStatus.DOWNLOADING || cur.status == OfflineDownloadStatus.QUEUED) {
                cur.copy(status = OfflineDownloadStatus.PAUSED, speedBytesPerSec = 0L, activeTransport = null)
            } else {
                cur
            }
        }
    }

    fun resumeDownload(jellyfinItemId: String): WatchDownloadEnqueueResult {
        val cur = store.get(jellyfinItemId)
            ?: return WatchDownloadEnqueueResult.Error("Download not found")
        if (cur.isCompleted && File(cur.localVideoPath).isFile) {
            return WatchDownloadEnqueueResult.AlreadyDownloaded(cur)
        }
        pausedFlags.remove(jellyfinItemId)
        cancelledFlags.remove(jellyfinItemId)
        val updated = store.update(jellyfinItemId) {
            it.copy(
                status = OfflineDownloadStatus.QUEUED,
                errorMessage = null,
                speedBytesPerSec = 0L,
                activeTransport = null,
            )
        } ?: cur
        startDownloadService()
        return WatchDownloadEnqueueResult.Enqueued(updated)
    }

    fun cancelDownload(jellyfinItemId: String) {
        cancelledFlags.computeIfAbsent(jellyfinItemId) { AtomicBoolean(false) }.set(true)
        pausedFlags.remove(jellyfinItemId)
        activeCalls.remove(jellyfinItemId)?.cancel()
        lanQueue.remove(jellyfinItemId)
        subtitleQueueInfo.remove(jellyfinItemId)
        store.remove(jellyfinItemId)
    }

    fun deleteDownload(jellyfinItemId: String) {
        cancelDownload(jellyfinItemId)
    }

    fun deleteAllDownloads() {
        val currentIds = store.items.value.map { it.jellyfinItemId }
        currentIds.forEach { id ->
            cancelledFlags.computeIfAbsent(id) { AtomicBoolean(false) }.set(true)
            activeCalls.remove(id)?.cancel()
        }
        pausedFlags.clear()
        lanQueue.clear()
        subtitleQueueInfo.clear()
        store.removeAll()
    }

    fun updateOfflineResume(
        jellyfinItemId: String,
        positionTicks: Long,
        runtimeTicks: Long,
        ended: Boolean = false,
    ) {
        store.updateResumePosition(
            jellyfinItemId = jellyfinItemId,
            positionTicks = positionTicks,
            runtimeTicks = runtimeTicks,
            markDirty = true,
            ended = ended,
            persist = false,
        )
        syncScope.launch {
            store.persistSnapshot()
        }
    }

    private val resumeSyncMutex = Mutex()

    suspend fun syncDirtyResumePositions(onlyItemId: String? = null): Boolean = resumeSyncMutex.withLock {
        initJob.join()
        val dirty = store.dirtyResumeItems()
        var success = true
        for (item in dirty) {
            if (onlyItemId != null && onlyItemId != item.jellyfinItemId) continue
            val res = api.postJson<SyncProgressBody, Unit>(
                pathOrUrl = "/pc/api/watch/progress",
                body = SyncProgressBody(
                    jellyfinItemId = item.jellyfinItemId,
                    mediaSourceId = item.mediaSourceId.ifBlank { item.jellyfinItemId },
                    positionTicks = item.resumePositionTicks,
                    completed = item.playbackEnded,
                    runtimeTicks = item.runtimeTicks,
                    event = "stop",
                    isPaused = false,
                ),
                timeoutMs = 8_000L,
            )
            if (res is ApiResult.Success) {
                store.markResumeSynced(item.jellyfinItemId, item)
            } else {
                success = false
            }
        }
        success
    }

    /**
     * Checks the server's current subtitle streams for a completed offline download, downloads any
     * missing external sidecar subtitles (e.g. added by Bazarr after the video was downloaded),
     * and updates [WatchOfflineStore]. Fails silently when offline or when the server is unreachable.
     */
    suspend fun syncSubtitlesBestEffort(jellyfinItemId: String): OfflineSubtitleSyncResult? {
        val id = jellyfinItemId.trim()
        if (id.isEmpty()) return null
        val existing = store.get(id)
        if (existing == null || !existing.isCompleted) return null

        var created: Deferred<OfflineSubtitleSyncResult?>? = null
        val deferred = inFlightSubtitleSyncs.computeIfAbsent(id) {
            val d = syncScope.async(start = CoroutineStart.LAZY) {
                try {
                    performSubtitleSync(id)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
            }
            created = d
            d
        }
        created?.invokeOnCompletion {
            inFlightSubtitleSyncs.remove(id, deferred)
        }
        return try {
            deferred.await()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun performSubtitleSync(id: String): OfflineSubtitleSyncResult? {
        val current = store.get(id) ?: return null
        if (!current.isCompleted) return null

        val res = api.postJson<SyncSubtitlesPlaybackRequest, SyncSubtitlesPlaybackResponse>(
            pathOrUrl = "/pc/api/watch/playback-info",
            body = SyncSubtitlesPlaybackRequest(jellyfinItemId = id),
            timeoutMs = 10_000L,
            forceTailscale = true,
        )
        val serverTracks = when (res) {
            is ApiResult.Success -> res.data.subtitleTracks
            is ApiResult.Error -> return null
        }

        val itemDir = store.itemDir(id).apply { mkdirs() }
        val existingFileNames = itemDir.listFiles()
            ?.filter { it.isFile && it.length() > 0L }
            ?.map { it.name }
            ?.toSet()
            .orEmpty()

        val plan = WatchOfflineHelpers.planSubtitleSync(
            saved = current.subtitles,
            serverTracks = serverTracks,
            existingFileNames = existingFileNames,
        )

        val base = api.tailscaleBaseUrl.trimEnd('/')
        val staleSet = plan.staleFileNamesToDelete.toSet()
        val usedNames = (plan.retained.map { it.localFileName } + (existingFileNames - staleSet)).toMutableSet()
        val added = mutableListOf<OfflineSubtitleTrack>()

        for (srv in plan.missingExternal) {
            val format = if (srv.deliveryUrl.substringBefore('?').endsWith(".srt", ignoreCase = true)) {
                "srt"
            } else {
                "vtt"
            }
            val fileName = WatchOfflineHelpers.uniqueSubtitleFileName(
                index = srv.index,
                language = srv.language,
                format = format,
                usedNames = usedNames,
            )
            val subUrl = resolveTailscaleUrl(base, srv.deliveryUrl)
            val dl = downloadSidecarWithMeta(
                url = subUrl,
                target = File(itemDir, fileName),
                client = subtitleSyncClient,
            )
            if (dl != null) {
                usedNames.add(fileName)
                added.add(
                    OfflineSubtitleTrack(
                        index = srv.index,
                        language = srv.language,
                        displayTitle = srv.displayTitle,
                        format = format,
                        localFileName = fileName,
                        isDefault = srv.isDefault,
                        isForced = srv.isForced,
                        isExternal = true,
                        etag = dl.etag,
                        revision = srv.revision,
                    ),
                )
            }
        }

        if (added.isEmpty() && !plan.metadataChanged) {
            return OfflineSubtitleSyncResult(
                item = current,
                addedTracks = emptyList(),
                metadataChanged = false,
            )
        }

        val merged = plan.retained + added
        val activeFileNames = merged.map { it.localFileName }.toSet()
        for (staleName in plan.staleFileNamesToDelete) {
            if (staleName !in activeFileNames) {
                runCatching { File(itemDir, staleName).delete() }
            }
        }
        val updated = store.update(id, persist = true) { cur ->
            if (!cur.isCompleted) cur else cur.copy(subtitles = merged)
        } ?: return null

        return OfflineSubtitleSyncResult(
            item = updated,
            addedTracks = added,
            metadataChanged = plan.metadataChanged,
        )
    }

    fun pauseAllActive() {
        store.items.value
            .filter { it.isActive }
            .forEach { pauseDownload(it.jellyfinItemId) }
    }

    private fun startDownloadService() {
        runCatching {
            ContextCompat.startForegroundService(
                appContext,
                Intent(appContext, WatchDownloadService::class.java)
                    .setAction(WatchDownloadService.ACTION_START),
            )
        }.onFailure { err ->
            Log.w(TAG, "Failed to start WatchDownloadService: ${err.message}")
        }
    }

    /**
     * Blocking sequential download loop invoked on a background worker thread by [WatchDownloadService].
     * Calls [onProgress] periodically with the latest snapshot and [onItemCompleted] when an item finishes.
     */
    internal fun drainQueueBlocking(
        onProgress: (OfflineWatchItem) -> Unit,
        onItemCompleted: (OfflineWatchItem) -> Unit,
    ) {
        while (true) {
            val next = store.nextQueuedItem() ?: break
            val id = next.jellyfinItemId
            if (cancelledFlags[id]?.get() == true) {
                store.remove(id)
                continue
            }
            if (pausedFlags[id]?.get() == true) {
                store.update(id) {
                    it.copy(status = OfflineDownloadStatus.PAUSED, speedBytesPerSec = 0L, activeTransport = null)
                }
                continue
            }
            downloadSingleItemBlocking(next, onProgress, onItemCompleted)
        }
    }

    private fun downloadSingleItemBlocking(
        initial: OfflineWatchItem,
        onProgress: (OfflineWatchItem) -> Unit,
        onItemCompleted: (OfflineWatchItem) -> Unit,
    ) {
        val id = initial.jellyfinItemId
        val itemDir = store.itemDir(id).apply { mkdirs() }
        var currentItem = initial

        // If this download is backed by an NVENC transcoder job that is still encoding, poll until ready
        if (!currentItem.transcodeJobId.isNullOrBlank() && currentItem.transcodeStatus != "ready") {
            val readyItem = awaitTranscodeReadyBlocking(currentItem, itemDir, onProgress) ?: return
            currentItem = readyItem
        }

        val videoFile = File(currentItem.localVideoPath.ifBlank { File(itemDir, currentItem.fileName).absolutePath })
        val startOffset = if (videoFile.isFile) videoFile.length() else 0L

        val activeItem = store.update(id) {
            it.copy(
                status = OfflineDownloadStatus.DOWNLOADING,
                downloadedBytes = startOffset,
                speedBytesPerSec = 0L,
                errorMessage = null,
                activeTransport = null,
            )
        } ?: currentItem
        onProgress(activeItem)

        val base = api.tailscaleBaseUrl.trimEnd('/')
        val fullUrl = resolveTailscaleUrl(base, currentItem.downloadUrl)
        if (fullUrl.isBlank()) {
            store.update(id) {
                it.copy(
                    status = OfflineDownloadStatus.FAILED,
                    errorMessage = "Missing download URL",
                    speedBytesPerSec = 0L,
                    activeTransport = null,
                )
            }
            return
        }

        // Credentials stay in memory. Re-fetch metadata after a process restart or pause.
        val lanEligible = currentItem.transcodeJobId.isNullOrBlank()
        val mediaSourceId = currentItem.mediaSourceId
        fun fetchLanInfo() = fetchDownloadInfoBlocking(base, id, mediaSourceId)
        fun selectLan(info: WatchDownloadInfoResponse?) = info
            ?.takeIf { mediaSourceMatches(mediaSourceId, it.mediaSourceId) }
            ?.run { WatchLan(lanBaseUrl, lanDirectUrl, lanServerId, lanToken).select(context) }
        var lanInfo = if (lanEligible) lanQueue.remove(id) ?: fetchLanInfo() else null
        val lan = selectLan(lanInfo)
        // Re-probe with the networks available now; refresh metadata only if the known LAN address fails.
        val lanResolver = {
            selectLan(lanInfo) ?: fetchLanInfo()?.let { fresh ->
                lanInfo = fresh
                selectLan(fresh)
            }
        }
        val result = WatchDownloadTransfer.downloadWithResume(
            lan = lan,
            lanResolver = lanResolver,
            client = downloadClient,
            url = fullUrl,
            userAgent = PcApiClient.USER_AGENT,
            videoFile = videoFile,
            initialTotalBytes = currentItem.totalBytes,
            isCancelled = { cancelledFlags[id]?.get() == true },
            isPaused = { pausedFlags[id]?.get() == true },
            onCallCreated = { call -> activeCalls[id] = call },
            onCallFinished = { activeCalls.remove(id) },
            onTransportChanged = { transport ->
                val snap = store.update(id, persist = false) {
                    if (it.activeTransport == transport) {
                        it
                    } else {
                        it.copy(activeTransport = transport)
                    }
                }
                if (snap != null) onProgress(snap)
            },
            onProgress = { downloadedBytes, totalBytes, speedBps, persist ->
                val snap = store.update(id, persist = persist) {
                    it.copy(
                        status = OfflineDownloadStatus.DOWNLOADING,
                        downloadedBytes = downloadedBytes,
                        totalBytes = maxOf(it.totalBytes, totalBytes),
                        speedBytesPerSec = speedBps,
                        errorMessage = null,
                    )
                }
                if (snap != null) onProgress(snap)
            },
            clockMs = { SystemClock.elapsedRealtime() },
        )

        when (result) {
            is WatchDownloadTransferResult.Completed -> {
                finalizeCompletedItem(id, itemDir, videoFile, result.totalBytes, onItemCompleted)
            }
            is WatchDownloadTransferResult.Cancelled -> {
                store.remove(id)
            }
            is WatchDownloadTransferResult.Paused -> {
                store.update(id) {
                    it.copy(
                        status = OfflineDownloadStatus.PAUSED,
                        downloadedBytes = result.downloadedBytes,
                        totalBytes = maxOf(it.totalBytes, result.totalBytes),
                        speedBytesPerSec = 0L,
                        activeTransport = null,
                    )
                }
            }
            is WatchDownloadTransferResult.TailscaleRequired -> {
                store.update(id) {
                    it.copy(
                        status = OfflineDownloadStatus.PAUSED,
                        downloadedBytes = result.downloadedBytes,
                        totalBytes = maxOf(it.totalBytes, result.totalBytes),
                        speedBytesPerSec = 0L,
                        errorMessage = "Connect to Tailscale to download video",
                        activeTransport = null,
                    )
                }
            }
            is WatchDownloadTransferResult.Failed -> {
                store.update(id) {
                    it.copy(
                        status = OfflineDownloadStatus.FAILED,
                        downloadedBytes = result.downloadedBytes,
                        totalBytes = maxOf(it.totalBytes, result.totalBytes),
                        speedBytesPerSec = 0L,
                        errorMessage = result.errorMessage,
                        activeTransport = null,
                    )
                }
            }
        }
    }

    private fun finalizeCompletedItem(
        id: String,
        itemDir: File,
        videoFile: File,
        writtenBytes: Long,
        onItemCompleted: (OfflineWatchItem) -> Unit,
    ) {
        val base = api.tailscaleBaseUrl.trimEnd('/')
        val current = store.get(id) ?: return

        val posterPath = downloadSidecarBestEffort(
            url = resolveTailscaleUrl(base, current.remotePosterUrl),
            target = File(itemDir, "poster.jpg"),
        )
        val stillPath = downloadSidecarBestEffort(
            url = resolveTailscaleUrl(base, current.remoteStillUrl),
            target = File(itemDir, "still.jpg"),
        )

        val subsInfo = subtitleQueueInfo.remove(id)?.takeIf { it.isNotEmpty() }
            ?: current.pendingSubtitles.takeIf { it.isNotEmpty() }
            ?: fetchDownloadInfoBlocking(base, id, current.mediaSourceId)?.subtitles.orEmpty()
        val savedSubs = mutableListOf<OfflineSubtitleTrack>()
        for (sub in subsInfo) {
            val safeSubName = WatchOfflineHelpers.sanitizeFileName(
                sub.fileName.ifBlank { "sub_${sub.index}.vtt" },
                fallback = "sub_${sub.index}.vtt",
            )
            val subUrl = resolveTailscaleUrl(base, sub.downloadUrl)
            val dl = downloadSidecarWithMeta(subUrl, File(itemDir, safeSubName))
            if (dl != null) {
                savedSubs.add(
                    OfflineSubtitleTrack(
                        index = sub.index,
                        language = sub.language,
                        displayTitle = sub.displayTitle,
                        format = sub.format.ifBlank { "vtt" },
                        localFileName = safeSubName,
                        isDefault = sub.isDefault,
                        isForced = sub.isForced,
                        isExternal = sub.isExternal,
                        etag = dl.etag,
                        revision = sub.revision,
                    ),
                )
            }
        }

        val finalSize = videoFile.length().coerceAtLeast(writtenBytes)
        val done = store.update(id, persist = true) {
            it.copy(
                status = OfflineDownloadStatus.COMPLETED,
                downloadedBytes = finalSize,
                totalBytes = maxOf(it.totalBytes, finalSize),
                speedBytesPerSec = 0L,
                errorMessage = null,
                localVideoPath = videoFile.absolutePath,
                localPosterPath = posterPath ?: it.localPosterPath,
                localStillPath = stillPath ?: it.localStillPath,
                subtitles = if (savedSubs.isNotEmpty()) savedSubs else it.subtitles,
                pendingSubtitles = emptyList(),
                completedAtMs = System.currentTimeMillis(),
                activeTransport = null,
            )
        }
        if (done != null) {
            if (done.subtitles.isEmpty()) {
                syncScope.launch {
                    syncSubtitlesBestEffort(id)
                }
            }
            onItemCompleted(done)
        }
    }

    private data class DownloadedSidecar(
        val path: String,
        val etag: String?,
    )

    private fun fetchDownloadInfoBlocking(
        base: String,
        jellyfinItemId: String,
        mediaSourceId: String,
    ): WatchDownloadInfoResponse? {
        return runCatching {
            val encId = URLEncoder.encode(jellyfinItemId, "UTF-8")
            val msPart = mediaSourceId.trim().takeIf { it.isNotEmpty() }?.let {
                "&mediaSourceId=${URLEncoder.encode(it, "UTF-8")}"
            }.orEmpty()
            val url = resolveTailscaleUrl(base, "/pc/api/watch/download-info?jellyfinItemId=$encId$msPart")
            if (url.isBlank()) return null
            val req = Request.Builder()
                .url(url)
                .get()
                .header("Accept", "application/json")
                .header("User-Agent", PcApiClient.USER_AGENT)
                .build()
            subtitleSyncClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val bodyStr = resp.body?.string().orEmpty()
                if (bodyStr.isBlank()) return null
                api.json.decodeFromString(WatchDownloadInfoResponse.serializer(), bodyStr)
            }
        }.getOrNull()
    }

    private fun downloadSidecarBestEffort(
        url: String,
        target: File,
        client: OkHttpClient = downloadClient,
    ): String? = downloadSidecarWithMeta(url, target, client)?.path

    private fun downloadSidecarWithMeta(
        url: String,
        target: File,
        client: OkHttpClient = downloadClient,
    ): DownloadedSidecar? {
        if (url.isBlank()) return null
        val tmp = File(target.parentFile, "${target.name}.tmp")
        return try {
            val req = Request.Builder()
                .url(url)
                .get()
                .header("User-Agent", PcApiClient.USER_AGENT)
                .header("Cache-Control", "no-cache")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body ?: return null
                val etag = resp.header("ETag")?.trim()?.takeIf { it.isNotEmpty() }
                FileOutputStream(tmp).use { out ->
                    body.byteStream().copyTo(out)
                }
                if (!tmp.isFile || tmp.length() <= 0L) {
                    tmp.delete()
                    return null
                }
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                if (target.isFile && target.length() > 0L) {
                    DownloadedSidecar(path = target.absolutePath, etag = etag)
                } else {
                    null
                }
            }
        } catch (_: Exception) {
            runCatching { tmp.delete() }
            null
        }
    }

    private fun resolveTailscaleUrl(base: String, pathOrUrl: String?): String {
        val raw = pathOrUrl?.trim().orEmpty()
        if (raw.isEmpty()) return ""
        if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
            return raw
        }
        val norm = if (raw.startsWith("/")) raw else "/$raw"
        return "$base$norm"
    }

    private fun awaitTranscodeReadyBlocking(
        initial: OfflineWatchItem,
        itemDir: File,
        onProgress: (OfflineWatchItem) -> Unit,
    ): OfflineWatchItem? {
        val id = initial.jellyfinItemId
        val jobId = initial.transcodeJobId?.trim()?.takeIf { it.isNotEmpty() } ?: return initial
        val base = api.tailscaleBaseUrl.trimEnd('/')
        val statusUrl = resolveTailscaleUrl(base, "/pc/api/watch/transcode/$jobId")
        var consecutivePollErrors = 0

        val startSnap = store.update(id, persist = false) {
            it.copy(
                status = OfflineDownloadStatus.DOWNLOADING,
                transcodeStatus = it.transcodeStatus ?: "transcoding",
                errorMessage = null,
            )
        } ?: initial
        onProgress(startSnap)

        while (true) {
            if (cancelledFlags[id]?.get() == true) {
                store.remove(id)
                return null
            }
            if (pausedFlags[id]?.get() == true) {
                store.update(id) { it.copy(status = OfflineDownloadStatus.PAUSED, speedBytesPerSec = 0L) }
                return null
            }

            try {
                val req = Request.Builder()
                    .url(statusUrl)
                    .get()
                    .header("Accept", "application/json")
                    .header("User-Agent", PcApiClient.USER_AGENT)
                    .build()
                val call = downloadClient.newCall(req)
                activeCalls[id] = call
                val job = try {
                    call.execute().use { resp ->
                        if (resp.code == 403) {
                            store.update(id) {
                                it.copy(
                                    status = OfflineDownloadStatus.PAUSED,
                                    errorMessage = "Connect to Tailscale to download video",
                                    speedBytesPerSec = 0L,
                                )
                            }
                            return null
                        }
                        if (!resp.isSuccessful) {
                            throw java.io.IOException("Transcoder HTTP ${resp.code}")
                        }
                        val bodyStr = resp.body?.string().orEmpty()
                        api.json.decodeFromString(WatchTranscodeJobResponse.serializer(), bodyStr)
                    }
                } finally {
                    activeCalls.remove(id, call)
                }

                consecutivePollErrors = 0
                when (job.status.trim().lowercase()) {
                    "ready" -> {
                        val safeName = WatchOfflineHelpers.sanitizeFileName(
                            job.fileName.ifBlank { initial.fileName },
                            fallback = "$id.mkv",
                        )
                        val targetFile = File(itemDir, safeName)
                        val dlUrl = job.downloadUrl.ifBlank { "/pc/api/watch/transcode/$jobId/file" }
                        val updated = store.update(id, persist = true) {
                            it.copy(
                                status = OfflineDownloadStatus.DOWNLOADING,
                                transcodeStatus = "ready",
                                transcodeProgress = 1f,
                                fileName = safeName,
                                localVideoPath = targetFile.absolutePath,
                                downloadUrl = dlUrl,
                                totalBytes = maxOf(it.totalBytes, job.sizeBytes),
                                errorMessage = null,
                            )
                        } ?: initial
                        onProgress(updated)
                        return updated
                    }
                    "error", "cancelled" -> {
                        store.update(id, persist = true) {
                            it.copy(
                                status = OfflineDownloadStatus.FAILED,
                                transcodeStatus = job.status,
                                errorMessage = job.error?.takeIf { msg -> msg.isNotBlank() } ?: "Server transcode failed",
                                speedBytesPerSec = 0L,
                            )
                        }
                        return null
                    }
                    else -> {
                        val snap = store.update(id, persist = false) {
                            it.copy(
                                status = OfflineDownloadStatus.DOWNLOADING,
                                transcodeStatus = job.status,
                                transcodeProgress = job.progress.coerceIn(0f, 1f),
                                errorMessage = null,
                            )
                        }
                        if (snap != null) onProgress(snap)
                    }
                }
            } catch (e: Exception) {
                if (cancelledFlags[id]?.get() == true) {
                    store.remove(id)
                    return null
                }
                if (pausedFlags[id]?.get() == true) {
                    store.update(id) { it.copy(status = OfflineDownloadStatus.PAUSED, speedBytesPerSec = 0L) }
                    return null
                }
                consecutivePollErrors++
                if (consecutivePollErrors >= 5) {
                    store.update(id, persist = true) {
                        it.copy(
                            status = OfflineDownloadStatus.FAILED,
                            errorMessage = e.message ?: "Lost connection while transcoding",
                            speedBytesPerSec = 0L,
                        )
                    }
                    return null
                }
            }

            try {
                Thread.sleep(TRANSCODE_POLL_INTERVAL_MS)
            } catch (_: InterruptedException) {
                return null
            }
        }
    }

    companion object {
        private const val TAG = "WatchDownloadMgr"
        private const val TRANSCODE_POLL_INTERVAL_MS = 1_500L
        private const val SMART_MAINTENANCE_COOLDOWN_MS = 15L * 60L * 1000L
    }
}
