package com.neekhar.pccontrol.feature.watch.player

import com.neekhar.pccontrol.core.network.ApiResult
import com.neekhar.pccontrol.core.network.PcApiClient
import com.neekhar.pccontrol.feature.seerr.PlayOnTvRequestBody
import com.neekhar.pccontrol.feature.seerr.PlayOnTvResponse
import com.neekhar.pccontrol.feature.tvremote.PROJECTOR_WAKE_SESSION_ID
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayGroupsResponse
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayOpenGroup
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlaySessionBootstrapRequest
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlaySessionBootstrapResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.decodeFromString
import okhttp3.OkHttpClient
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class WatchPlaybackStopSnapshot(
    val jellyfinItemId: String,
    val tmdbId: Int? = null,
    val mediaType: String = "movie",
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val positionTicks: Long = 0L,
    val runtimeTicks: Long = 0L,
    val completed: Boolean = false,
    val updatedAtMs: Long = System.currentTimeMillis(),
    val syncJob: Job? = null,
)

class WatchPlayerRepository(
    private val api: PcApiClient,
    private val cacheTtlMs: Long = PLAYBACK_INFO_CACHE_TTL_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private data class CachedPlaybackInfo(
        val response: WatchPlaybackInfoResponse,
        val cachedAtMs: Long,
    )

    private val playbackCache = ConcurrentHashMap<String, CachedPlaybackInfo>()
    private val inFlightPrefetches =
        ConcurrentHashMap<String, CompletableDeferred<ApiResult<WatchPlaybackInfoResponse>>>()
    private val playbackStopLock = Any()
    private val recentPlaybackStops = LinkedHashMap<String, WatchPlaybackStopSnapshot>()
    private val _playbackStops = MutableSharedFlow<WatchPlaybackStopSnapshot>(extraBufferCapacity = 16)
    val playbackStops: SharedFlow<WatchPlaybackStopSnapshot> = _playbackStops.asSharedFlow()

    companion object {
        const val PLAYBACK_INFO_CACHE_TTL_MS = 60_000L
        private const val MAX_CACHE_ENTRIES = 24
        private const val STOP_SNAPSHOT_TTL_MS = 120_000L
        private const val MAX_STOP_SNAPSHOTS = 16
    }

    private fun normalizeItemId(raw: String?): String =
        raw?.trim()?.replace("-", "")?.lowercase(Locale.US).orEmpty()

    private fun mediaTypeMatches(snapshotType: String, queryType: String?): Boolean {
        val q = queryType?.trim()?.lowercase(Locale.US).orEmpty()
        if (q.isEmpty()) return true
        val s = snapshotType.trim().lowercase(Locale.US)
        if (q == "tv") return s == "tv" || s == "episode"
        return s == q
    }

    /**
     * Records a local playback stop/completion immediately (before the HTTP call finishes) so
     * Details/Home screens can update optimistically on frame 1 and await [WatchPlaybackStopSnapshot.syncJob]
     * before fetching fresh Jellyfin metadata.
     */
    fun recordPlaybackStop(snapshot: WatchPlaybackStopSnapshot) {
        clearPlaybackCache()
        val normId = normalizeItemId(snapshot.jellyfinItemId)
        if (normId.isNotEmpty()) {
            val now = clockMs()
            val stamped = if (snapshot.updatedAtMs > 0L) snapshot else snapshot.copy(updatedAtMs = now)
            synchronized(playbackStopLock) {
                recentPlaybackStops.remove(normId)
                recentPlaybackStops[normId] = stamped
                val iter = recentPlaybackStops.entries.iterator()
                while (iter.hasNext()) {
                    val entry = iter.next()
                    val age = now - entry.value.updatedAtMs
                    if (age < 0L || age > STOP_SNAPSHOT_TTL_MS) {
                        iter.remove()
                    }
                }
                while (recentPlaybackStops.size > MAX_STOP_SNAPSHOTS) {
                    val oldestKey = recentPlaybackStops.entries.firstOrNull()?.key ?: break
                    recentPlaybackStops.remove(oldestKey)
                }
            }
            _playbackStops.tryEmit(stamped)
        }
    }

    fun findRecentStop(
        jellyfinItemId: String? = null,
        tmdbId: Int? = null,
        mediaType: String? = null,
        maxAgeMs: Long = STOP_SNAPSHOT_TTL_MS,
    ): WatchPlaybackStopSnapshot? {
        val now = clockMs()
        val normId = normalizeItemId(jellyfinItemId)
        synchronized(playbackStopLock) {
            if (normId.isNotEmpty()) {
                val direct = recentPlaybackStops[normId]
                if (direct != null && (now - direct.updatedAtMs) in 0L..maxAgeMs) {
                    return direct
                }
            }
            if (tmdbId != null && tmdbId > 0) {
                return recentPlaybackStops.values
                    .filter { snap ->
                        snap.tmdbId == tmdbId &&
                            mediaTypeMatches(snap.mediaType, mediaType) &&
                            (now - snap.updatedAtMs) in 0L..maxAgeMs
                    }
                    .maxByOrNull { it.updatedAtMs }
            }
            return null
        }
    }

    fun latestRecentStop(maxAgeMs: Long = 30_000L): WatchPlaybackStopSnapshot? {
        val now = clockMs()
        synchronized(playbackStopLock) {
            return recentPlaybackStops.values
                .filter { (now - it.updatedAtMs) in 0L..maxAgeMs }
                .maxByOrNull { it.updatedAtMs }
        }
    }

    suspend fun awaitPendingStopSync(
        jellyfinItemId: String? = null,
        tmdbId: Int? = null,
        mediaType: String? = null,
        timeoutMs: Long = 6_000L,
    ) {
        val normId = normalizeItemId(jellyfinItemId)
        val jobs: List<Job> = synchronized(playbackStopLock) {
            recentPlaybackStops.values
                .filter { snap ->
                    val job = snap.syncJob ?: return@filter false
                    if (!job.isActive) return@filter false
                    when {
                        normId.isNotEmpty() -> normalizeItemId(snap.jellyfinItemId) == normId ||
                            (tmdbId != null && tmdbId > 0 && snap.tmdbId == tmdbId && mediaTypeMatches(snap.mediaType, mediaType))
                        tmdbId != null && tmdbId > 0 -> snap.tmdbId == tmdbId && mediaTypeMatches(snap.mediaType, mediaType)
                        else -> true
                    }
                }
                .mapNotNull { it.syncJob }
        }
        if (jobs.isEmpty()) return
        withTimeoutOrNull(timeoutMs) {
            for (job in jobs) {
                job.join()
            }
        }
    }

    internal fun cacheKey(
        jellyfinItemId: String?,
        tmdbId: Int?,
        mediaType: String?,
        season: Int?,
        episode: Int?,
    ): String? {
        val jf = jellyfinItemId?.trim()?.takeIf { it.isNotEmpty() }
        if (jf != null) return "jf:$jf"
        if (tmdbId != null && tmdbId > 0) {
            val mt = mediaType?.trim()?.lowercase(Locale.US).orEmpty()
            return "tmdb:$tmdbId:$mt:${season ?: -1}:${episode ?: -1}"
        }
        return null
    }

    private fun getFreshCached(key: String): WatchPlaybackInfoResponse? {
        val entry = playbackCache[key] ?: return null
        val age = clockMs() - entry.cachedAtMs
        if (age in 0L..cacheTtlMs) {
            return entry.response
        }
        playbackCache.remove(key, entry)
        return null
    }

    private fun storeCached(requestKey: String?, response: WatchPlaybackInfoResponse) {
        val now = clockMs()
        if (playbackCache.size >= MAX_CACHE_ENTRIES) {
            playbackCache.entries.removeIf { (_, v) ->
                val age = now - v.cachedAtMs
                age < 0L || age > cacheTtlMs
            }
            if (playbackCache.size >= MAX_CACHE_ENTRIES) {
                playbackCache.clear()
            }
        }
        val entry = CachedPlaybackInfo(response = response, cachedAtMs = now)
        if (requestKey != null) {
            playbackCache[requestKey] = entry
        }
        val jfId = response.jellyfinItemId.trim()
        if (jfId.isNotEmpty()) {
            playbackCache["jf:$jfId"] = entry
        }
    }

    fun clearPlaybackCache() {
        playbackCache.clear()
    }

    fun resolveTailscaleUrl(pathOrUrl: String?): String {
        val raw = pathOrUrl?.trim().orEmpty()
        if (raw.isEmpty()) return ""
        if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
            return raw
        }
        val base = api.tailscaleBaseUrl.trimEnd('/')
        val norm = if (raw.startsWith("/")) raw else "/$raw"
        return "$base$norm"
    }

    /**
     * Quietly warms the short-TTL playback-info cache over Tailscale so tapping Play starts
     * buffering frame 1 immediately without waiting on `/pc/api/watch/playback-info`.
     * Never throws (except cancellation) and never mutates UI or transport failure state.
     */
    suspend fun prefetchPlaybackInfo(
        jellyfinItemId: String? = null,
        tmdbId: Int? = null,
        mediaType: String? = null,
        season: Int? = null,
        episode: Int? = null,
    ) {
        val key = cacheKey(jellyfinItemId, tmdbId, mediaType, season, episode) ?: return
        if (getFreshCached(key) != null) return
        val deferred = CompletableDeferred<ApiResult<WatchPlaybackInfoResponse>>()
        if (inFlightPrefetches.putIfAbsent(key, deferred) != null) return
        try {
            val res = fetchPlaybackInfoRaw(
                jellyfinItemId = jellyfinItemId,
                tmdbId = tmdbId,
                mediaType = mediaType,
                season = season,
                episode = episode,
                maxBitrate = null,
                audioStreamIndex = null,
            )
            if (res is ApiResult.Success) {
                storeCached(key, res.data)
            }
            deferred.complete(res)
        } catch (e: CancellationException) {
            deferred.cancel(e)
            throw e
        } catch (t: Throwable) {
            // Best-effort prefetch; swallow network/serialization errors silently.
            deferred.complete(ApiResult.Error(statusCode = 0, message = t.message ?: "Prefetch failed", cause = t))
        } finally {
            inFlightPrefetches.remove(key, deferred)
        }
    }

    suspend fun getPlaybackInfo(
        jellyfinItemId: String? = null,
        tmdbId: Int? = null,
        mediaType: String? = null,
        season: Int? = null,
        episode: Int? = null,
        maxBitrate: Long? = null,
        audioStreamIndex: Int? = null,
        mediaSourceId: String? = null,
        useCache: Boolean = true,
    ): ApiResult<WatchPlaybackInfoResponse> {
        val hasExplicitOverride = maxBitrate != null || audioStreamIndex != null || !mediaSourceId.isNullOrBlank()
        val key = if (!hasExplicitOverride) {
            cacheKey(jellyfinItemId, tmdbId, mediaType, season, episode)
        } else {
            null
        }
        if (useCache && key != null) {
            getFreshCached(key)?.let { cached ->
                return ApiResult.Success(cached, statusCode = 200)
            }
            inFlightPrefetches[key]?.let { inFlight ->
                val awaited = try {
                    inFlight.await()
                } catch (_: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    null
                }
                if (awaited is ApiResult.Success) {
                    return awaited
                }
            }
        }
        val res = fetchPlaybackInfoRaw(
            jellyfinItemId = jellyfinItemId,
            tmdbId = tmdbId,
            mediaType = mediaType,
            season = season,
            episode = episode,
            maxBitrate = maxBitrate,
            audioStreamIndex = audioStreamIndex,
            mediaSourceId = mediaSourceId,
        )
        if (res is ApiResult.Success && !hasExplicitOverride) {
            storeCached(key, res.data)
        }
        return res
    }

    private suspend fun fetchPlaybackInfoRaw(
        jellyfinItemId: String?,
        tmdbId: Int?,
        mediaType: String?,
        season: Int?,
        episode: Int?,
        maxBitrate: Long?,
        audioStreamIndex: Int?,
        mediaSourceId: String? = null,
    ): ApiResult<WatchPlaybackInfoResponse> {
        return api.postJson<WatchPlaybackInfoRequest, WatchPlaybackInfoResponse>(
            pathOrUrl = "/pc/api/watch/playback-info",
            body = WatchPlaybackInfoRequest(
                jellyfinItemId = jellyfinItemId?.takeIf { it.isNotBlank() },
                tmdbId = tmdbId?.takeIf { it > 0 },
                mediaType = mediaType?.takeIf { it.isNotBlank() },
                season = season,
                episode = episode,
                maxBitrate = maxBitrate,
                audioStreamIndex = audioStreamIndex,
                mediaSourceId = mediaSourceId?.takeIf { it.isNotBlank() },
            ),
            timeoutMs = 20_000L,
            forceTailscale = true,
        )
    }

    suspend fun reportProgress(request: WatchProgressRequest): ApiResult<Unit> {
        return api.postJson<WatchProgressRequest, Unit>(
            pathOrUrl = "/pc/api/watch/progress",
            body = request,
            timeoutMs = 8_000L,
        )
    }

    suspend fun searchRemoteSubtitles(
        jellyfinItemId: String,
        language: String = "eng",
    ): ApiResult<WatchSubtitleSearchResponse> {
        val encId = URLEncoder.encode(jellyfinItemId.trim(), "UTF-8")
        val encLang = URLEncoder.encode(language.trim().ifBlank { "eng" }, "UTF-8")
        return api.getJson<WatchSubtitleSearchResponse>(
            "/pc/api/watch/subtitles/search?jellyfinItemId=$encId&language=$encLang",
            timeoutMs = 20_000L,
        )
    }

    suspend fun downloadRemoteSubtitle(
        jellyfinItemId: String,
        subtitleId: String,
    ): ApiResult<WatchSubtitleDownloadResponse> {
        return api.postJson<WatchSubtitleDownloadRequest, WatchSubtitleDownloadResponse>(
            pathOrUrl = "/pc/api/watch/subtitles/download",
            body = WatchSubtitleDownloadRequest(
                jellyfinItemId = jellyfinItemId.trim(),
                subtitleId = subtitleId.trim(),
            ),
            timeoutMs = 20_000L,
        )
    }

    suspend fun applySubtitleOffset(
        jellyfinItemId: String,
        subtitleStreamIndex: Int?,
        offsetSeconds: Double,
    ): ApiResult<WatchSubtitleOffsetResponse> {
        return api.postJson<WatchSubtitleOffsetRequest, WatchSubtitleOffsetResponse>(
            pathOrUrl = "/pc/api/watch/subtitles/offset",
            body = WatchSubtitleOffsetRequest(
                jellyfinItemId = jellyfinItemId.trim(),
                subtitleStreamIndex = subtitleStreamIndex,
                offsetSeconds = offsetSeconds,
            ),
            timeoutMs = 25_000L,
        )
    }

    suspend fun getSubtitleCues(
        itemId: String,
        subtitleIndex: Int,
        positionMs: Long,
        windowMs: Long = 20_000L,
        mediaSourceId: String? = null,
    ): ApiResult<WatchSubtitleCuesResponse> {
        val encId = URLEncoder.encode(itemId.trim(), "UTF-8")
        val safePos = positionMs.coerceAtLeast(0L)
        val safeWin = windowMs.coerceIn(1_000L, 120_000L)
        val msPart = mediaSourceId?.trim()?.takeIf { it.isNotEmpty() }?.let {
            "&mediaSourceId=${URLEncoder.encode(it, "UTF-8")}"
        }.orEmpty()
        return api.getJson<WatchSubtitleCuesResponse>(
            pathOrUrl = "/pc/api/watch/subtitles/cues?itemId=$encId&subtitleIndex=$subtitleIndex&positionMs=$safePos&windowMs=$safeWin$msPart",
            timeoutMs = 15_000L,
        )
    }

    suspend fun autoSyncSubtitle(
        itemId: String,
        subtitleIndex: Int,
        mediaSourceId: String? = null,
        reloadTv: Boolean? = null,
        sessionId: String? = null,
        deviceName: String? = null,
    ): ApiResult<WatchSubtitleAutoSyncResponse> {
        return api.postJson<WatchSubtitleAutoSyncRequest, WatchSubtitleAutoSyncResponse>(
            pathOrUrl = "/pc/api/watch/subtitles/auto-sync",
            body = WatchSubtitleAutoSyncRequest(
                itemId = itemId.trim(),
                subtitleIndex = subtitleIndex,
                mediaSourceId = mediaSourceId?.trim()?.takeIf { it.isNotEmpty() },
                reloadTv = reloadTv,
                sessionId = sessionId?.trim()?.takeIf { it.isNotEmpty() },
                deviceName = deviceName?.trim()?.takeIf { it.isNotEmpty() },
            ),
            timeoutMs = 300_000L,
        )
    }

    suspend fun shiftSubtitleFile(
        itemId: String,
        subtitleIndex: Int,
        offsetMs: Long,
        mediaSourceId: String? = null,
        reloadTv: Boolean? = null,
        sessionId: String? = null,
        deviceName: String? = null,
    ): ApiResult<WatchSubtitleShiftResponse> {
        return api.postJson<WatchSubtitleShiftRequest, WatchSubtitleShiftResponse>(
            pathOrUrl = "/pc/api/watch/subtitles/shift",
            body = WatchSubtitleShiftRequest(
                itemId = itemId.trim(),
                subtitleIndex = subtitleIndex,
                offsetMs = offsetMs,
                mediaSourceId = mediaSourceId?.trim()?.takeIf { it.isNotEmpty() },
                reloadTv = reloadTv,
                sessionId = sessionId?.trim()?.takeIf { it.isNotEmpty() },
                deviceName = deviceName?.trim()?.takeIf { it.isNotEmpty() },
            ),
            timeoutMs = 30_000L,
        )
    }

    suspend fun restoreSubtitleFile(
        itemId: String,
        subtitleIndex: Int,
        mediaSourceId: String? = null,
        reloadTv: Boolean? = null,
        sessionId: String? = null,
        deviceName: String? = null,
    ): ApiResult<WatchSubtitleRestoreResponse> {
        return api.postJson<WatchSubtitleRestoreRequest, WatchSubtitleRestoreResponse>(
            pathOrUrl = "/pc/api/watch/subtitles/restore",
            body = WatchSubtitleRestoreRequest(
                itemId = itemId.trim(),
                subtitleIndex = subtitleIndex,
                mediaSourceId = mediaSourceId?.trim()?.takeIf { it.isNotEmpty() },
                reloadTv = reloadTv,
                sessionId = sessionId?.trim()?.takeIf { it.isNotEmpty() },
                deviceName = deviceName?.trim()?.takeIf { it.isNotEmpty() },
            ),
            timeoutMs = 30_000L,
        )
    }

    fun okHttpClient(): OkHttpClient = api.okHttpClient

    suspend fun bootstrapSyncPlaySession(
        deviceId: String,
        deviceName: String,
        forceRefresh: Boolean = false,
    ): ApiResult<SyncPlaySessionBootstrapResponse> {
        return api.postJson<SyncPlaySessionBootstrapRequest, SyncPlaySessionBootstrapResponse>(
            pathOrUrl = "/pc/api/watch/syncplay/session",
            body = SyncPlaySessionBootstrapRequest(
                deviceId = deviceId,
                deviceName = deviceName,
                forceRefresh = forceRefresh,
            ),
            timeoutMs = 15_000L,
            forceTailscale = true,
        )
    }

    suspend fun getSyncPlayGroups(): ApiResult<SyncPlayGroupsResponse> {
        return api.getJson<SyncPlayGroupsResponse>(
            pathOrUrl = "/pc/api/watch/syncplay/groups",
            timeoutMs = 10_000L,
        )
    }

    fun streamSyncPlayGroups(): Flow<List<SyncPlayOpenGroup>> {
        return api.sharedSseEventFlow("/pc/api/stream?topics=syncplay").mapNotNull { ev ->
            if (ev.event != "syncplay") return@mapNotNull null
            runCatching {
                api.json.decodeFromString<SyncPlayGroupsResponse>(ev.data).groups
            }.getOrNull()
        }
    }

    suspend fun handoffToTv(
        jellyfinItemId: String,
        mediaType: String,
        title: String,
        positionTicks: Long,
        sessionId: String? = null,
        deviceName: String? = null,
        startSyncPlay: Boolean = false,
        syncPlayGroupId: String? = null,
    ): ApiResult<PlayOnTvResponse> {
        val normType = if (mediaType.equals("episode", ignoreCase = true)) "episode" else "movie"
        val isProjectorWake = sessionId == PROJECTOR_WAKE_SESSION_ID
        val cleanGroupId = syncPlayGroupId?.trim()?.takeIf { it.isNotEmpty() }
        val wantsSyncPlay = startSyncPlay || cleanGroupId != null
        return api.postJson<PlayOnTvRequestBody, PlayOnTvResponse>(
            pathOrUrl = "/pc/api/jellyfin/play-on-tv",
            body = PlayOnTvRequestBody(
                jellyfinItemId = jellyfinItemId,
                mediaType = normType,
                title = title,
                startPositionTicks = positionTicks.takeIf { it > 0L },
                sessionId = if (isProjectorWake) null else sessionId?.takeIf { it.isNotBlank() },
                deviceName = deviceName?.takeIf { it.isNotBlank() },
                autoWake = if (isProjectorWake) true else null,
                startSyncPlay = if (wantsSyncPlay) true else null,
                syncPlayGroupId = cleanGroupId,
            ),
            timeoutMs = if (isProjectorWake) 35_000L else 12_000L,
        )
    }
}
