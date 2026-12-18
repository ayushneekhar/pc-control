package com.neekhar.pccontrol.feature.watch.player

import com.neekhar.pccontrol.feature.watch.WatchLan
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.neekhar.pccontrol.core.network.ApiResult
import com.neekhar.pccontrol.core.network.PcApiClient
import com.neekhar.pccontrol.feature.tvremote.PROJECTOR_WAKE_SESSION_ID
import com.neekhar.pccontrol.core.network.ApiTransport
import com.neekhar.pccontrol.core.network.ApiTransportManager
import com.neekhar.pccontrol.core.storage.AppPrefs
import com.neekhar.pccontrol.feature.seerr.WatchMediaSourceOption
import com.neekhar.pccontrol.feature.watch.downloads.OfflineWatchItem
import com.neekhar.pccontrol.feature.watch.downloads.WatchDownloadManager
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayClient
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayManager
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayPlayerCommand
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File

data class PlayerSubtitleEntry(
    val id: String,
    val label: String,
    val language: String,
    val uri: String,
    val format: String = "vtt",
    val isExternal: Boolean = false,
    val isDefault: Boolean = false,
    val isForced: Boolean = false,
    val isServerExternal: Boolean? = null,
    val exoEmbeddedGroupIndex: Int? = null,
    val exoTrackIndex: Int = 0,
    val exoFormatId: String? = null,
)

data class PlayerAudioEntry(
    val id: String,
    val index: Int,
    val label: String,
    val language: String,
    val codec: String = "",
    val isDefault: Boolean = false,
)

@Immutable
data class PlaybackTick(
    val positionMs: Long = 0L,
    val bufferedMs: Long = 0L,
)

@Immutable
data class WatchPlayerUiState(
    val loading: Boolean = true,
    val error: String? = null,
    val tailscaleRequired: Boolean = false,
    val isOffline: Boolean = false,
    val jellyfinItemId: String = "",
    val mediaSourceId: String = "",
    val playSessionId: String = "",
    val mediaType: String = "movie",
    val title: String = "",
    val subtitle: String? = null,
    val streamUri: String? = null,
    val isHls: Boolean = false,
    val streamVersion: Int = 0,
    val autoPlayOnLoad: Boolean = true,
    val startPositionMs: Long = 0L,
    val runtimeMs: Long = 0L,
    val qualityOptions: List<WatchQualityOption> = emptyList(),
    val selectedQualityId: String = "original",
    val audioTracks: List<PlayerAudioEntry> = emptyList(),
    val selectedAudioIndex: Int? = null,
    val subtitleTracks: List<PlayerSubtitleEntry> = emptyList(),
    val selectedSubtitleId: String? = null,
    val hlsAttachedSubtitleId: String? = null,
    val chapters: List<WatchChapter> = emptyList(),
    val segments: List<WatchMediaSegment> = emptyList(),
    val dismissedSegmentKeys: Set<String> = emptySet(),
    val trickplay: WatchTrickplayInfo? = null,
    val nextEpisode: WatchNextEpisode? = null,
    val nextEpisodeDismissed: Boolean = false,
    val nextEpisodeCountdownSec: Int? = null,
    val playbackSpeed: Float = 1.0f,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = true,
    val isEnded: Boolean = false,
    val durationMs: Long = 0L,
    val activeSegment: WatchMediaSegment? = null,
    val showNextEpisodeCard: Boolean = false,
    val controlsVisible: Boolean = true,
    val isLocked: Boolean = false,
    val activeSheet: WatchPlayerSheet = WatchPlayerSheet.NONE,
    val castingToTv: Boolean = false,
    val toastMessage: String? = null,
    // Online subtitle search & download (Jellyfin remote providers)
    val subtitleSearchOpen: Boolean = false,
    val subtitleSearchLanguage: String = "eng",
    val subtitleSearchLoading: Boolean = false,
    val subtitleSearchError: String? = null,
    val subtitleSearchResults: List<WatchRemoteSubtitle> = emptyList(),
    val downloadingSubtitleId: String? = null,
    // Multi-version MediaSources + Phone/DeX player polish
    val mediaSources: List<WatchMediaSourceOption> = emptyList(),
    val aspectMode: PlayerAspectMode = PlayerAspectMode.FIT,
    val audioBoostDb: Int = 0,
    val sleepTimerPreset: SleepTimerPreset = SleepTimerPreset.OFF,
    val sleepTimerRemainingSec: Int? = null,
    val subtitleOffsetSeconds: Double = 0.0,
    val subtitleOffsetMs: Long = 0L,
    val subtitleCacheBust: Long = 0L,
    val subtitleOffsetBusy: Boolean = false,
    val subtitleSyncOpen: Boolean = false,
    val subtitleAutoSyncBusy: Boolean = false,
    val subtitleAutoSyncResultText: String? = null,
    val subtitleSaveBusy: Boolean = false,
    val subtitleRestoreBusy: Boolean = false,
    val subtitleHasBackup: Boolean = false,
    val subtitleCanWriteFile: Boolean = false,
    val subtitleCanShiftFile: Boolean = false,
    val subtitleCuesLoading: Boolean = false,
    val subtitleCuesError: String? = null,
    val subtitleCues: List<WatchSubtitleCue> = emptyList(),
    val subtitleFontSize: String = "medium",
    val subtitleBgOpacity: Int = 170,
    val overlaySubtitleActive: Boolean = false,
    val overlaySubtitleLoading: Boolean = false,
    val overlaySubtitleError: String? = null,
) {
    val isInOutroSegment: Boolean
        get() = activeSegment?.type?.equals("Outro", ignoreCase = true) == true

    val selectedQualityLabel: String
        get() = qualityOptions.firstOrNull { it.id == selectedQualityId }?.label
            ?: if (isOffline) "Offline" else "Original"
}

sealed interface WatchPlayerEvent {
    data object HandedOffToTv : WatchPlayerEvent
    data object SleepTimerPause : WatchPlayerEvent
    data object PlaybackCompleted : WatchPlayerEvent
}

class WatchPlayerViewModel(
    private val playerRepo: WatchPlayerRepository,
    private val downloadManager: WatchDownloadManager,
    private val transportManager: ApiTransportManager,
    private val initialJellyfinItemId: String?,
    private val initialTmdbId: Int?,
    private val initialMediaType: String?,
    private val initialSeason: Int?,
    private val initialEpisode: Int?,
    private val preferOffline: Boolean = false,
    private val prefs: AppPrefs? = null,
    private val initialSyncPlayGroupId: String? = null,
    private val initialMediaSourceId: String? = null,
    private val appVersion: String = SyncPlayClient.DEFAULT_APP_VERSION,
) : ViewModel() {

    @Volatile internal var directRoute: Pair<String, WatchLan>? = null
        private set

    private val _uiState = MutableStateFlow(WatchPlayerUiState())
    val uiState: StateFlow<WatchPlayerUiState> = _uiState.asStateFlow()

    private val _playbackTick = MutableStateFlow(PlaybackTick())
    val playbackTick: StateFlow<PlaybackTick> = _playbackTick.asStateFlow()

    private val _overlayCues = MutableStateFlow<List<ParsedSubtitleCue>>(emptyList())
    val overlayCues: StateFlow<List<ParsedSubtitleCue>> = _overlayCues.asStateFlow()

    @Volatile
    private var latestPositionMs: Long = 0L

    private val _events = MutableSharedFlow<WatchPlayerEvent>(extraBufferCapacity = 2)
    val events: SharedFlow<WatchPlayerEvent> = _events.asSharedFlow()

    private val syncPlayClient = SyncPlayClient(
        baseOkHttpClient = playerRepo.okHttpClient(),
        scope = viewModelScope,
        appVersion = appVersion,
    )
    private val syncPlayManager = SyncPlayManager(
        scope = viewModelScope,
        client = syncPlayClient,
        bootstrapSession = { forceRefresh ->
            val deviceId = prefs?.getOrCreateSyncPlayDeviceId() ?: "pc-control-android"
            playerRepo.bootstrapSyncPlaySession(
                deviceId = deviceId,
                deviceName = SyncPlayClient.defaultDeviceName(),
                forceRefresh = forceRefresh,
            )
        },
        fetchEnrichedGroups = { playerRepo.getSyncPlayGroups() },
        onToast = { msg -> showToast(msg) },
    )
    val syncPlayState: StateFlow<SyncPlayUiState> = syncPlayManager.state
    val syncPlayCommands: SharedFlow<SyncPlayPlayerCommand> = syncPlayManager.commands

    private var loadJob: Job? = null
    private var progressSyncJob: Job? = null
    private var seekDebounceJob: Job? = null
    private var nextEpCountdownJob: Job? = null
    private var toastClearJob: Job? = null
    private var subtitleSearchJob: Job? = null
    private var subtitleOffsetJob: Job? = null
    private var subtitleCuesJob: Job? = null
    private var subtitleAutoSyncJob: Job? = null
    private var subtitleSaveJob: Job? = null
    private var subtitleRestoreJob: Job? = null
    private var overlaySubtitleJob: Job? = null
    private var sleepTimerJob: Job? = null
    private var offlineSubtitleSyncJob: Job? = null
    private var lastNonNullSubtitleId: String? = null
    private var offlineSidecarTracks: List<PlayerSubtitleEntry> = emptyList()
    private var offlineEmbeddedTracks: List<ExoEmbeddedTextTrack> = emptyList()
    private var attachedOfflineSidecarIds: Set<String> = emptySet()
    private var userChangedSubtitle = false
    private var startedReported = false
    private var fallbackAttempted = false
    private var lastLocalSaveMs = 0L
    private var pendingInitialSeekMs = 0L
    private var hasPlaybackStartedOrSeeked = false
    private var lastStopReportedPosMs: Long = -1L
    private var lastStopReportedItemId: String = ""
    private var lastStopReportedCompleted: Boolean = false
    private var currentTmdbId: Int? = initialTmdbId
    private var currentSeasonNumber: Int? = initialSeason
    private var currentEpisodeNumber: Int? = initialEpisode

    companion object {
        // Application-lifetime scope so Back/onCleared NEVER cancels final progress/stop POSTs
        private val progressScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private const val PERIODIC_SYNC_MS = 10_000L
        private const val SEEK_SYNC_DEBOUNCE_MS = 2_000L
    }

    init {
        prefs?.let { appPrefs ->
            val snap = appPrefs.current.value
            _uiState.update {
                it.copy(
                    subtitleFontSize = snap.subtitleFontSize,
                    subtitleBgOpacity = snap.subtitleBgOpacity,
                )
            }
        }
        viewModelScope.launch {
            syncPlayCommands.collect { cmd ->
                if (cmd is SyncPlayPlayerCommand.SwitchItem) {
                    loadItem(
                        jellyfinItemId = cmd.jellyfinItemId,
                        tmdbId = null,
                        mediaType = null,
                        season = null,
                        episode = null,
                        preferOffline = false,
                        overrideStartPositionMs = cmd.startPositionMs,
                        autoPlayOnLoad = cmd.autoPlay,
                    )
                }
            }
        }
        viewModelScope.launch {
            transportManager.activeTransport.collect { transport ->
                if (transport == ApiTransport.TAILSCALE) {
                    syncPlayManager.onNetworkAvailable()
                }
            }
        }
        val autoJoinGroup = initialSyncPlayGroupId?.trim()?.takeIf { it.isNotEmpty() }
        loadItem(
            jellyfinItemId = initialJellyfinItemId,
            tmdbId = initialTmdbId,
            mediaType = initialMediaType,
            season = initialSeason,
            episode = initialEpisode,
            preferOffline = preferOffline,
            autoPlayOnLoad = autoJoinGroup == null,
            overrideMediaSourceId = initialMediaSourceId,
        )
        if (autoJoinGroup != null) {
            syncPlayManager.joinGroup(autoJoinGroup)
        }
    }

    fun retry() {
        transportManager.reprobeNow()
        val cur = _uiState.value
        loadItem(
            jellyfinItemId = cur.jellyfinItemId.takeIf { it.isNotBlank() } ?: initialJellyfinItemId,
            tmdbId = initialTmdbId,
            mediaType = initialMediaType,
            season = initialSeason,
            episode = initialEpisode,
            preferOffline = preferOffline,
            forceRefresh = true,
            autoPlayOnLoad = !syncPlayState.value.joined,
        )
    }

    private fun loadItem(
        jellyfinItemId: String?,
        tmdbId: Int?,
        mediaType: String?,
        season: Int?,
        episode: Int?,
        preferOffline: Boolean,
        forceRefresh: Boolean = false,
        overrideStartPositionMs: Long? = null,
        autoPlayOnLoad: Boolean = true,
        overrideMediaSourceId: String? = null,
    ) {
        loadJob?.cancel()
        progressSyncJob?.cancel()
        seekDebounceJob?.cancel()
        nextEpCountdownJob?.cancel()
        offlineSubtitleSyncJob?.cancel()
        cancelTrackSyncJobs()
        overlaySubtitleJob?.cancel()
        _overlayCues.value = emptyList()
        offlineSidecarTracks = emptyList()
        offlineEmbeddedTracks = emptyList()
        attachedOfflineSidecarIds = emptySet()
        userChangedSubtitle = false
        startedReported = false
        fallbackAttempted = false
        pendingInitialSeekMs = 0L
        hasPlaybackStartedOrSeeked = false
        lastStopReportedPosMs = -1L
        lastStopReportedItemId = ""
        lastStopReportedCompleted = false
        if (tmdbId != null && tmdbId > 0) currentTmdbId = tmdbId
        if (season != null) currentSeasonNumber = season
        if (episode != null) currentEpisodeNumber = episode

        loadJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    loading = true,
                    error = null,
                    tailscaleRequired = false,
                    isEnded = false,
                    segments = emptyList(),
                    dismissedSegmentKeys = emptySet(),
                    trickplay = null,
                    nextEpisodeDismissed = false,
                    nextEpisodeCountdownSec = null,
                    activeSheet = WatchPlayerSheet.NONE,
                )
            }

            // 1. Check for a completed local offline file first
            val offlineCandidate = findOfflineMatch(jellyfinItemId, tmdbId, mediaType)
            if (offlineCandidate != null && offlineCandidate.isCompleted) {
                // Playing an already-downloaded file locally is instant & zero-bandwidth
                activateOfflineItem(
                    item = offlineCandidate,
                    overrideStartPositionMs = overrideStartPositionMs,
                    autoPlayOnLoad = autoPlayOnLoad,
                )
                return@launch
            }

            // 2. Directly fetch playback info over Tailscale serverUrl (never gate on cached transport state)
            val res = playerRepo.getPlaybackInfo(
                jellyfinItemId = jellyfinItemId,
                tmdbId = tmdbId,
                mediaType = mediaType,
                season = season,
                episode = episode,
                mediaSourceId = overrideMediaSourceId,
                useCache = !forceRefresh && overrideMediaSourceId.isNullOrBlank(),
            )
            when (res) {
                is ApiResult.Error -> {
                    val isTs = res.statusCode == 0 ||
                        (res.statusCode == 403 && res.rawBody?.contains("tailscaleRequired") == true)
                    _uiState.update {
                        it.copy(
                            loading = false,
                            tailscaleRequired = isTs,
                            error = if (isTs) {
                                "Connect to Tailscale to stream video."
                            } else {
                                res.message
                            },
                        )
                    }
                }
                is ApiResult.Success -> {
                    transportManager.markTailscaleReachable()
                    activateOnlinePlayback(
                        info = res.data,
                        overrideStartPositionMs = overrideStartPositionMs,
                        autoPlayOnLoad = autoPlayOnLoad,
                    )
                }
            }
        }
    }

    private fun isTailscaleActive(): Boolean =
        transportManager.resolveTransport() == ApiTransport.TAILSCALE

    private fun findOfflineMatch(
        jellyfinItemId: String?,
        tmdbId: Int?,
        mediaType: String?,
    ): OfflineWatchItem? {
        val byId = jellyfinItemId?.takeIf { it.isNotBlank() }?.let { downloadManager.getItem(it) }
        if (byId != null && byId.isCompleted && File(byId.localVideoPath).isFile) {
            return byId
        }
        if (tmdbId != null && tmdbId > 0 && !mediaType.isNullOrBlank()) {
            val byTmdb = downloadManager.findByTmdb(tmdbId, mediaType)
            if (byTmdb != null && byTmdb.isCompleted && File(byTmdb.localVideoPath).isFile) {
                return byTmdb
            }
        }
        return null
    }

    private fun buildOfflineSidecarEntries(item: OfflineWatchItem): List<PlayerSubtitleEntry> {
        val itemDir = downloadManager.store.itemDir(item.jellyfinItemId)
        val usedIds = mutableSetOf<String>()
        return item.subtitles.mapNotNull { sub ->
            val f = File(itemDir, sub.localFileName)
            if (!f.isFile || f.length() <= 0L) return@mapNotNull null
            val baseId = "sub:${sub.index}"
            val id = if (usedIds.add(baseId)) {
                baseId
            } else {
                val alt = "sub:${sub.index}:${sub.localFileName}"
                usedIds.add(alt)
                alt
            }
            PlayerSubtitleEntry(
                id = id,
                label = sub.displayTitle.ifBlank {
                    WatchPlayerHelpers.displayLanguageName(sub.language)
                        .ifBlank { sub.language.uppercase().ifBlank { "Subtitle ${sub.index}" } }
                },
                language = sub.language,
                uri = WatchPlayerHelpers.toLocalFileUri(f),
                format = sub.format,
                isExternal = true,
                isDefault = sub.isDefault,
                isForced = sub.isForced,
                isServerExternal = sub.isExternal,
            )
        }
    }

    private fun activateOfflineItem(
        item: OfflineWatchItem,
        overrideStartPositionMs: Long? = null,
        autoPlayOnLoad: Boolean = true,
    ) {
        val sidecars = buildOfflineSidecarEntries(item)
        offlineSidecarTracks = sidecars
        offlineEmbeddedTracks = emptyList()
        attachedOfflineSidecarIds = sidecars.map { it.id }.toSet()
        userChangedSubtitle = false
        val subs = WatchPlayerHelpers.mergeOfflineSubtitles(sidecars, emptyList())
        val defaultSub = subs.firstOrNull { it.isDefault }?.id
        val startMs = overrideStartPositionMs?.coerceAtLeast(0L)
            ?: WatchPlayerHelpers.ticksToMs(item.playableResumeTicks)
        val runtimeMs = WatchPlayerHelpers.ticksToMs(item.runtimeTicks)
        if (item.tmdbId > 0) currentTmdbId = item.tmdbId
        if (item.seasonNumber != null) currentSeasonNumber = item.seasonNumber
        if (item.episodeNumber != null) currentEpisodeNumber = item.episodeNumber
        pendingInitialSeekMs = startMs
        hasPlaybackStartedOrSeeked = false
        syncPlayManager.updateLoadedItem(item.jellyfinItemId, item.mediaSourceId)

        latestPositionMs = startMs
        _playbackTick.value = PlaybackTick(positionMs = startMs, bufferedMs = startMs)
        _uiState.update { cur ->
            cur.copy(
                loading = false,
                error = null,
                tailscaleRequired = false,
                isOffline = true,
                jellyfinItemId = item.jellyfinItemId,
                mediaSourceId = item.mediaSourceId,
                playSessionId = "",
                mediaType = item.mediaType,
                title = item.title,
                subtitle = item.subtitle,
                streamUri = WatchPlayerHelpers.toLocalFileUri(File(item.localVideoPath)),
                isHls = false,
                streamVersion = cur.streamVersion + 1,
                autoPlayOnLoad = autoPlayOnLoad,
                startPositionMs = startMs,
                runtimeMs = runtimeMs,
                durationMs = runtimeMs,
                activeSegment = null,
                showNextEpisodeCard = false,
                qualityOptions = emptyList(),
                selectedQualityId = "offline",
                audioTracks = emptyList(),
                selectedAudioIndex = null,
                subtitleTracks = subs,
                selectedSubtitleId = defaultSub,
                hlsAttachedSubtitleId = null,
                overlaySubtitleActive = usesOverlaySubtitles(subs.firstOrNull { it.id == defaultSub }),
                overlaySubtitleLoading = false,
                overlaySubtitleError = null,
                chapters = emptyList(),
                segments = emptyList(),
                dismissedSegmentKeys = emptySet(),
                trickplay = null,
                nextEpisode = null,
                isBuffering = true,
            ).withResetTrackSyncState()
        }
        reloadOverlaySubtitles()
        syncOfflineSubtitles(item.jellyfinItemId)
    }

    fun onOfflineEmbeddedTextTracks(tracks: List<ExoEmbeddedTextTrack>) {
        val cur = _uiState.value
        if (!cur.isOffline) return
        if (tracks == offlineEmbeddedTracks) return
        offlineEmbeddedTracks = tracks
        val merged = WatchPlayerHelpers.mergeOfflineSubtitles(offlineSidecarTracks, offlineEmbeddedTracks)
        var selectionChanged = false
        _uiState.update { st ->
            if (!st.isOffline) return@update st
            val stillValidSelected = st.selectedSubtitleId?.takeIf { selId ->
                merged.any { it.id == selId }
            }
            val nextSelected = stillValidSelected ?: if (!userChangedSubtitle) {
                merged.firstOrNull { it.isDefault }?.id
            } else {
                null
            }
            if (merged == st.subtitleTracks && nextSelected == st.selectedSubtitleId) {
                st
            } else {
                selectionChanged = nextSelected != st.selectedSubtitleId
                val nextEntry = merged.firstOrNull { it.id == nextSelected }
                st.copy(
                    subtitleTracks = merged,
                    selectedSubtitleId = nextSelected,
                    overlaySubtitleActive = usesOverlaySubtitles(nextEntry),
                )
            }
        }
        if (selectionChanged) {
            reloadOverlaySubtitles()
        }
    }

    private fun syncOfflineSubtitles(jellyfinItemId: String) {
        offlineSubtitleSyncJob?.cancel()
        offlineSubtitleSyncJob = viewModelScope.launch {
            val result = downloadManager.syncSubtitlesBestEffort(jellyfinItemId) ?: return@launch
            if (result.addedTracks.isEmpty() && !result.metadataChanged) return@launch
            val latest = _uiState.value
            if (!latest.isOffline || latest.jellyfinItemId != jellyfinItemId) return@launch

            val updatedSidecars = buildOfflineSidecarEntries(result.item)
            val prevSidecarIds = offlineSidecarTracks.map { it.id }.toSet()
            offlineSidecarTracks = updatedSidecars
            val merged = WatchPlayerHelpers.mergeOfflineSubtitles(offlineSidecarTracks, offlineEmbeddedTracks)

            val newlyAddedDefault = if (!userChangedSubtitle && latest.selectedSubtitleId == null) {
                updatedSidecars.firstOrNull { it.id !in prevSidecarIds && it.isDefault }
            } else {
                null
            }

            attachedOfflineSidecarIds = updatedSidecars.map { it.id }.toSet()
            var shouldReloadOverlay = false
            _uiState.update { cur ->
                if (!cur.isOffline || cur.jellyfinItemId != jellyfinItemId) return@update cur
                val nextSelected = newlyAddedDefault?.id
                    ?: cur.selectedSubtitleId?.takeIf { selId -> merged.any { it.id == selId } }
                val nextEntry = merged.firstOrNull { it.id == nextSelected }
                if (nextSelected != cur.selectedSubtitleId || result.addedTracks.isNotEmpty()) {
                    shouldReloadOverlay = true
                }
                cur.copy(
                    subtitleTracks = merged,
                    selectedSubtitleId = nextSelected,
                    overlaySubtitleActive = usesOverlaySubtitles(nextEntry),
                )
            }
            if (shouldReloadOverlay) {
                reloadOverlaySubtitles(forceReload = true)
            }
        }
    }

    private fun activateOnlinePlayback(
        info: WatchPlaybackInfoResponse,
        overrideStartPositionMs: Long? = null,
        autoPlayOnLoad: Boolean = true,
    ) {
        directRoute = if (info.lanDirectUrl.isNotBlank() && info.directStreamUrl.isNotBlank()) {
            playerRepo.resolveTailscaleUrl(info.directStreamUrl) to
                WatchLan(info.lanBaseUrl, info.lanDirectUrl, info.lanServerId, info.lanToken)
        } else null
        val options = info.qualityOptions.map { opt ->
            opt.copy(streamUrl = playerRepo.resolveTailscaleUrl(opt.streamUrl))
        }
        val audioEntries = info.audioTracks.map { tr ->
            PlayerAudioEntry(
                id = "aud:${tr.index}",
                index = tr.index,
                label = tr.displayTitle.ifBlank { tr.language.uppercase().ifBlank { "Audio ${tr.index}" } },
                language = tr.language,
                codec = tr.codec,
                isDefault = tr.isDefault,
            )
        }
        val defaultAudio = audioEntries.firstOrNull { it.isDefault } ?: audioEntries.firstOrNull()
        val defaultAudioIdx = defaultAudio?.index

        // With Jellyfin's Media3 FFmpeg audio decoder enabled (EXTENSION_RENDERER_MODE_ON),
        // TrueHD / DTS / DTS-HD / EAC3 / FLAC / ALAC / Opus / Vorbis decode natively on-device
        // during Direct Play with zero server transcoding; reactive HLS fallback stays as a safety net.
        val chosen = WatchPlayerHelpers.selectInitialQuality(options, info.recommendedQualityId)
        var chosenUrl = chosen?.streamUrl?.takeIf { it.isNotBlank() }
            ?: playerRepo.resolveTailscaleUrl(info.directStreamUrl.ifBlank { info.hlsUrl })
        val chosenIsHls = chosen?.isHls ?: chosenUrl.contains(".m3u8", ignoreCase = true)
        if (chosenIsHls && defaultAudioIdx != null) {
            chosenUrl = WatchPlayerHelpers.withAudioStreamIndex(chosenUrl, defaultAudioIdx)
        }

        val subEntries = info.subtitleTracks.map { sub ->
            PlayerSubtitleEntry(
                id = "sub:${sub.index}",
                label = sub.displayTitle.ifBlank { sub.language.uppercase().ifBlank { "Subtitle ${sub.index}" } },
                language = sub.language,
                uri = playerRepo.resolveTailscaleUrl(sub.deliveryUrl),
                format = "vtt",
                isExternal = sub.isExternal,
                isDefault = sub.isDefault,
                isForced = sub.isForced,
            )
        }
        // In HLS mode, only default-select external subtitles on startup so we never trigger
        // a slow server-side ffmpeg subtitle extraction before playback begins.
        val defaultSubId = if (chosenIsHls) {
            subEntries.firstOrNull { it.isDefault && it.isExternal }?.id
        } else {
            subEntries.firstOrNull { it.isDefault }?.id
        }

        val resolvedTrickplay = info.trickplay?.takeIf {
            it.thumbnailCount > 0 && it.tileUrlTemplate.isNotBlank()
        }?.let { tp ->
            tp.copy(tileUrlTemplate = playerRepo.resolveTailscaleUrl(tp.tileUrlTemplate))
        }

        val resolvedChapters = info.chapters.map { ch ->
            ch.copy(
                imageUrl = ch.imageUrl?.takeIf { it.isNotBlank() }?.let { playerRepo.resolveTailscaleUrl(it) },
            )
        }

        val startMs = overrideStartPositionMs?.coerceAtLeast(0L)
            ?: WatchPlayerHelpers.ticksToMs(info.resumePositionTicks)
        val runtimeMs = WatchPlayerHelpers.ticksToMs(info.runtimeTicks)
        pendingInitialSeekMs = startMs
        hasPlaybackStartedOrSeeked = false
        syncPlayManager.updateLoadedItem(info.jellyfinItemId, info.mediaSourceId)

        latestPositionMs = startMs
        _playbackTick.value = PlaybackTick(positionMs = startMs, bufferedMs = startMs)
        val initialActiveSeg = WatchPlayerHelpers.activeSegment(info.segments, startMs)
        val initialInOutro = initialActiveSeg?.type?.equals("Outro", ignoreCase = true) == true
        val initialShowNext = WatchPlayerHelpers.shouldShowNextEpisodeOverlay(
            positionMs = startMs,
            durationMs = runtimeMs,
            isEnded = false,
            hasNextEpisode = info.nextEpisode != null,
            dismissed = false,
            inOutroSegment = initialInOutro,
        )

        _uiState.update { cur ->
            cur.copy(
                loading = false,
                error = null,
                tailscaleRequired = false,
                isOffline = false,
                jellyfinItemId = info.jellyfinItemId,
                mediaSourceId = info.mediaSourceId,
                mediaSources = info.mediaSources,
                playSessionId = info.playSessionId,
                mediaType = info.mediaType,
                title = info.title,
                subtitle = info.subtitle,
                streamUri = chosenUrl,
                isHls = chosenIsHls,
                streamVersion = cur.streamVersion + 1,
                autoPlayOnLoad = autoPlayOnLoad,
                startPositionMs = startMs,
                runtimeMs = runtimeMs,
                durationMs = runtimeMs,
                activeSegment = initialActiveSeg,
                showNextEpisodeCard = initialShowNext,
                qualityOptions = options,
                selectedQualityId = chosen?.id ?: "original",
                audioTracks = audioEntries,
                selectedAudioIndex = defaultAudioIdx,
                subtitleTracks = subEntries,
                selectedSubtitleId = defaultSubId,
                subtitleOffsetSeconds = 0.0,
                subtitleOffsetMs = 0L,
                subtitleCacheBust = 0L,
                subtitleOffsetBusy = false,
                subtitleSyncOpen = false,
                subtitleAutoSyncBusy = false,
                subtitleAutoSyncResultText = null,
                subtitleSaveBusy = false,
                subtitleRestoreBusy = false,
                subtitleHasBackup = false,
                subtitleCanWriteFile = false,
                subtitleCanShiftFile = false,
                subtitleCuesLoading = false,
                subtitleCuesError = null,
                subtitleCues = emptyList(),
                overlaySubtitleActive = usesOverlaySubtitles(subEntries.firstOrNull { it.id == defaultSubId }),
                overlaySubtitleLoading = false,
                overlaySubtitleError = null,
                hlsAttachedSubtitleId = null,
                chapters = resolvedChapters,
                segments = info.segments,
                dismissedSegmentKeys = emptySet(),
                trickplay = resolvedTrickplay,
                nextEpisode = info.nextEpisode,
                isBuffering = true,
                subtitleSearchOpen = false,
                subtitleSearchLoading = false,
                subtitleSearchError = null,
                subtitleSearchResults = emptyList(),
                downloadingSubtitleId = null,
            )
        }
        reloadOverlaySubtitles()
        startPeriodicProgressSync()
    }

    private fun startPeriodicProgressSync() {
        progressSyncJob?.cancel()
        progressSyncJob = viewModelScope.launch {
            while (true) {
                delay(PERIODIC_SYNC_MS)
                val st = _uiState.value
                if (st.isPlaying && st.jellyfinItemId.isNotBlank() && canPersistPosition(st)) {
                    sendOnlineProgressSnapshot(st, positionMs = latestPositionMs, event = "progress", isPaused = false)
                }
            }
        }
    }

    /**
     * Guard against the classic `0:00` overwrite bug: do not report `position == 0`
     * before an initial resume seek (`pendingInitialSeekMs > 0`) has settled and playback started.
     */
    private fun canPersistPosition(st: WatchPlayerUiState, positionMs: Long = latestPositionMs): Boolean {
        if (st.jellyfinItemId.isBlank()) return false
        if (pendingInitialSeekMs > 0L && !hasPlaybackStartedOrSeeked) return false
        if (positionMs <= 0L && !hasPlaybackStartedOrSeeked && !st.isEnded) return false
        return true
    }

    private fun computeNextEpisodeVisible(
        st: WatchPlayerUiState,
        positionMs: Long,
        durationMs: Long,
        isEnded: Boolean,
        activeSeg: WatchMediaSegment?,
    ): Boolean = WatchPlayerHelpers.shouldShowNextEpisodeOverlay(
        positionMs = positionMs,
        durationMs = durationMs.takeIf { it > 0L } ?: st.runtimeMs,
        isEnded = isEnded,
        hasNextEpisode = st.nextEpisode != null,
        dismissed = st.nextEpisodeDismissed,
        inOutroSegment = activeSeg?.type?.equals("Outro", ignoreCase = true) == true,
    )

    fun onUserSeek(targetPositionMs: Long) {
        val safePos = targetPositionMs.coerceAtLeast(0L)
        hasPlaybackStartedOrSeeked = true
        pendingInitialSeekMs = 0L
        lastStopReportedPosMs = -1L
        lastStopReportedCompleted = false
        latestPositionMs = safePos
        _playbackTick.value = _playbackTick.value.copy(positionMs = safePos)
        val cur = _uiState.value
        val nextSeg = WatchPlayerHelpers.activeSegment(cur.segments, safePos)
        val nextShow = computeNextEpisodeVisible(cur, safePos, cur.durationMs, cur.isEnded, nextSeg)
        if (nextSeg != cur.activeSegment || nextShow != cur.showNextEpisodeCard) {
            _uiState.update { it.copy(activeSegment = nextSeg, showNextEpisodeCard = nextShow) }
        }
        seekDebounceJob?.cancel()
        seekDebounceJob = viewModelScope.launch {
            delay(SEEK_SYNC_DEBOUNCE_MS)
            val st = _uiState.value
            if (st.jellyfinItemId.isNotBlank() && canPersistPosition(st)) {
                persistCurrentPosition(event = "progress", isPaused = !st.isPlaying)
            }
        }
    }

    fun onPlaybackProgress(
        positionMs: Long,
        bufferedMs: Long,
        durationMs: Long,
        isPlaying: Boolean,
        isBuffering: Boolean,
        isEnded: Boolean,
    ) {
        val prev = _uiState.value
        val safeDur = if (durationMs > 0L) durationMs else prev.durationMs
        val rawPos = positionMs.coerceAtLeast(0L)

        // Guard against ExoPlayer reporting 0ms while preparing an initial resume seek
        val waitingForInitialSeek = pendingInitialSeekMs > 0L && !hasPlaybackStartedOrSeeked
        val effectivePos = if (waitingForInitialSeek && rawPos < 1_000L && !isEnded) {
            latestPositionMs.coerceAtLeast(pendingInitialSeekMs)
        } else {
            if (isPlaying && (pendingInitialSeekMs <= 0L || rawPos >= 1_000L)) {
                hasPlaybackStartedOrSeeked = true
                pendingInitialSeekMs = 0L
            }
            rawPos
        }

        if (isPlaying && !isEnded) {
            lastStopReportedPosMs = -1L
            lastStopReportedCompleted = false
        }

        val effectiveBuf = bufferedMs.coerceAtLeast(effectivePos)
        latestPositionMs = effectivePos
        val prevTick = _playbackTick.value
        if (prevTick.positionMs != effectivePos || prevTick.bufferedMs != effectiveBuf) {
            _playbackTick.value = PlaybackTick(positionMs = effectivePos, bufferedMs = effectiveBuf)
        }

        val nextActiveSeg = WatchPlayerHelpers.activeSegment(prev.segments, effectivePos)
        val nextShowNextEp = computeNextEpisodeVisible(prev, effectivePos, safeDur, isEnded, nextActiveSeg)

        // Only emit top-level UiState when non-tick fields or segment/outro visibility actually change.
        if (
            safeDur != prev.durationMs ||
            isPlaying != prev.isPlaying ||
            isBuffering != prev.isBuffering ||
            isEnded != prev.isEnded ||
            nextActiveSeg != prev.activeSegment ||
            nextShowNextEp != prev.showNextEpisodeCard
        ) {
            _uiState.update { cur ->
                cur.copy(
                    durationMs = safeDur,
                    isPlaying = isPlaying,
                    isBuffering = isBuffering,
                    isEnded = isEnded,
                    activeSegment = nextActiveSeg,
                    showNextEpisodeCard = nextShowNextEp,
                )
            }
        }

        val updated = _uiState.value
        if (!startedReported && isPlaying && updated.jellyfinItemId.isNotBlank() && !updated.isOffline && canPersistPosition(updated, effectivePos)) {
            startedReported = true
            progressScope.launch {
                withContext(NonCancellable) {
                    sendOnlineProgressSnapshot(updated, positionMs = effectivePos, event = "start", isPaused = false)
                }
            }
        }

        if (prev.isPlaying && !isPlaying && !isEnded && canPersistPosition(updated, effectivePos)) {
            persistCurrentPosition(event = "progress", isPaused = true)
        }

        // Periodically save offline resume ticks locally (persisted off-main on Dispatchers.IO)
        if (updated.isOffline && canPersistPosition(updated)) {
            val now = System.currentTimeMillis()
            if (now - lastLocalSaveMs >= 15_000L) {
                lastLocalSaveMs = now
                downloadManager.updateOfflineResume(
                    jellyfinItemId = updated.jellyfinItemId,
                    positionTicks = WatchPlayerHelpers.msToTicks(effectivePos),
                    runtimeTicks = WatchPlayerHelpers.msToTicks(safeDur),
                )
            }
        }

        // Trigger Next Episode countdown, Sleep Timer pause, or auto-close on end
        if (isEnded && !prev.isEnded) {
            hasPlaybackStartedOrSeeked = true
            val completedPosMs = safeDur.takeIf { it > 0L }
                ?: updated.runtimeMs.takeIf { it > 0L }
                ?: effectivePos
            reportStopSync(explicitPositionMs = completedPosMs, completed = true)
            if (prev.sleepTimerPreset == SleepTimerPreset.END_OF_EPISODE) {
                sleepTimerJob?.cancel()
                _uiState.update {
                    it.copy(
                        sleepTimerPreset = SleepTimerPreset.OFF,
                        sleepTimerRemainingSec = null,
                        nextEpisodeDismissed = true,
                    )
                }
                showToast("Sleep timer paused playback")
                _events.tryEmit(WatchPlayerEvent.SleepTimerPause)
            } else if (prev.nextEpisode != null && !prev.nextEpisodeDismissed) {
                startNextEpisodeCountdown()
            } else {
                _events.tryEmit(WatchPlayerEvent.PlaybackCompleted)
            }
        }
    }

    fun onPlayerError(message: String) {
        val st = _uiState.value
        // Auto-fallback once from Direct Play to 1080p NVENC HLS transcode on any PlaybackException
        // (including MediaCodecAudioRenderer / NO_UNSUPPORTED_TYPE / decoder init failures)
        if (!st.isOffline && !st.isHls && !fallbackAttempted) {
            val hlsFallback = WatchPlayerHelpers.selectHlsFallbackQuality(st.qualityOptions)
            if (hlsFallback != null) {
                fallbackAttempted = true
                showToast("Switching to transcoded stream…")
                selectQualityInternal(hlsFallback.id, preserveInitialAutoPlay = true)
                return
            }
        }
        _uiState.update {
            it.copy(
                isBuffering = false,
                error = message.ifBlank { "Playback error occurred." },
            )
        }
    }

    fun onDirectPlayAudioUnsupported() {
        val st = _uiState.value
        if (st.isOffline || st.isHls || fallbackAttempted) return
        val hlsFallback = WatchPlayerHelpers.selectHlsFallbackQuality(st.qualityOptions) ?: return
        fallbackAttempted = true
        showToast("Switching to transcoded audio…")
        selectQualityInternal(hlsFallback.id, preserveInitialAutoPlay = true)
    }

    fun selectQuality(qualityId: String) {
        selectQualityInternal(qualityId, preserveInitialAutoPlay = false)
    }

    private fun selectQualityInternal(qualityId: String, preserveInitialAutoPlay: Boolean) {
        val st = _uiState.value
        val opt = st.qualityOptions.firstOrNull { it.id == qualityId } ?: return
        if (!opt.isHls) {
            fallbackAttempted = false
        }
        var url = opt.streamUrl
        val audioIdx = st.selectedAudioIndex
        if (opt.isHls && audioIdx != null) {
            url = WatchPlayerHelpers.withAudioStreamIndex(url, audioIdx)
        }
        val currentSub = st.subtitleTracks.firstOrNull { it.id == st.selectedSubtitleId }
        val nextHlsAttached = if (opt.isHls && currentSub != null && !currentSub.isExternal) {
            currentSub.id
        } else {
            null
        }
        _uiState.update { cur ->
            val nextAutoPlay = if (preserveInitialAutoPlay && !hasPlaybackStartedOrSeeked) {
                cur.autoPlayOnLoad
            } else {
                cur.isPlaying
            }
            cur.copy(
                selectedQualityId = opt.id,
                streamUri = url,
                isHls = opt.isHls,
                startPositionMs = latestPositionMs.coerceAtLeast(0L),
                autoPlayOnLoad = nextAutoPlay,
                streamVersion = cur.streamVersion + 1,
                selectedSubtitleId = cur.selectedSubtitleId,
                hlsAttachedSubtitleId = nextHlsAttached,
                activeSheet = WatchPlayerSheet.NONE,
                isBuffering = true,
                error = null,
            )
        }
    }

    fun selectAudioTrack(audioIndex: Int) {
        val st = _uiState.value
        if (st.selectedAudioIndex == audioIndex) {
            closeSheet()
            return
        }
        if (st.isHls && !st.streamUri.isNullOrBlank()) {
            // HLS transcode must specify AudioStreamIndex on upstream URL
            val updatedUrl = WatchPlayerHelpers.withAudioStreamIndex(st.streamUri, audioIndex)
            _uiState.update { cur ->
                cur.copy(
                    selectedAudioIndex = audioIndex,
                    streamUri = updatedUrl,
                    startPositionMs = latestPositionMs.coerceAtLeast(0L),
                    autoPlayOnLoad = cur.isPlaying,
                    streamVersion = cur.streamVersion + 1,
                    activeSheet = WatchPlayerSheet.NONE,
                    isBuffering = true,
                )
            }
        } else {
            // Direct / local file: ExoPlayer (with FFmpeg audio extension) switches track in-place without reloading
            _uiState.update {
                it.copy(
                    selectedAudioIndex = audioIndex,
                    activeSheet = WatchPlayerSheet.NONE,
                )
            }
        }
    }

    private fun usesOverlaySubtitles(entry: PlayerSubtitleEntry?): Boolean =
        entry != null && entry.uri.isNotBlank()

    private fun cancelTrackSyncJobs() {
        subtitleOffsetJob?.cancel()
        subtitleCuesJob?.cancel()
        subtitleAutoSyncJob?.cancel()
        subtitleSaveJob?.cancel()
        subtitleRestoreJob?.cancel()
    }

    private fun WatchPlayerUiState.withResetTrackSyncState(): WatchPlayerUiState = copy(
        subtitleOffsetMs = 0L,
        subtitleOffsetSeconds = 0.0,
        subtitleOffsetBusy = false,
        subtitleAutoSyncBusy = false,
        subtitleAutoSyncResultText = null,
        subtitleSaveBusy = false,
        subtitleRestoreBusy = false,
        subtitleHasBackup = false,
        subtitleCanWriteFile = false,
        subtitleCanShiftFile = false,
        subtitleCuesLoading = false,
        subtitleCuesError = null,
        subtitleCues = emptyList(),
    )

    private fun reloadOverlaySubtitles(forceReload: Boolean = false) {
        overlaySubtitleJob?.cancel()
        val st = _uiState.value
        val reqItemId = st.jellyfinItemId
        val reqSubId = st.selectedSubtitleId
        val entry = st.subtitleTracks.firstOrNull { it.id == reqSubId }

        _overlayCues.value = emptyList()
        if (!usesOverlaySubtitles(entry) || entry == null) {
            _uiState.update {
                it.copy(
                    overlaySubtitleActive = false,
                    overlaySubtitleLoading = false,
                    overlaySubtitleError = null,
                )
            }
            return
        }

        _uiState.update {
            it.copy(
                overlaySubtitleActive = true,
                overlaySubtitleLoading = true,
                overlaySubtitleError = null,
            )
        }
        val cacheBust = when {
            st.subtitleCacheBust > 0L -> st.subtitleCacheBust
            forceReload -> System.currentTimeMillis()
            else -> 0L
        }
        overlaySubtitleJob = viewModelScope.launch {
            try {
                val rawText = withContext(Dispatchers.IO) {
                    if (WatchPlayerHelpers.isLocalFileUri(entry.uri)) {
                        val file = WatchPlayerHelpers.resolveLocalFile(entry.uri)
                        file.readText(Charsets.UTF_8)
                    } else {
                        val fetchUrl = WatchPlayerHelpers.withSubtitleQueryParams(
                            url = entry.uri,
                            offsetMs = 0L,
                            cacheBust = cacheBust,
                        )
                        val req = Request.Builder()
                            .url(fetchUrl)
                            .get()
                            .header("User-Agent", PcApiClient.USER_AGENT)
                            .header("Cache-Control", "no-cache")
                            .build()
                        playerRepo.okHttpClient().newCall(req).execute().use { resp ->
                            if (!resp.isSuccessful) {
                                throw java.io.IOException("HTTP ${resp.code}")
                            }
                            resp.body?.string().orEmpty()
                        }
                    }
                }
                val parsed = withContext(Dispatchers.Default) {
                    WebVttCueEngine.parseVttOrSrt(rawText)
                }
                val latest = _uiState.value
                if (latest.jellyfinItemId != reqItemId || latest.selectedSubtitleId != reqSubId) {
                    return@launch
                }
                _overlayCues.value = parsed
                _uiState.update { cur ->
                    if (cur.jellyfinItemId != reqItemId || cur.selectedSubtitleId != reqSubId) {
                        return@update cur
                    }
                    cur.copy(
                        overlaySubtitleActive = true,
                        overlaySubtitleLoading = false,
                        overlaySubtitleError = null,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                val latest = _uiState.value
                if (latest.jellyfinItemId != reqItemId || latest.selectedSubtitleId != reqSubId) {
                    return@launch
                }
                _overlayCues.value = emptyList()
                val errMsg = t.message?.takeIf { it.isNotBlank() } ?: "Could not load subtitle track"
                _uiState.update { cur ->
                    if (cur.jellyfinItemId != reqItemId || cur.selectedSubtitleId != reqSubId) {
                        return@update cur
                    }
                    cur.copy(
                        overlaySubtitleActive = true,
                        overlaySubtitleLoading = false,
                        overlaySubtitleError = errMsg,
                    )
                }
                showToast("Subtitle load failed: $errMsg")
            }
        }
    }

    fun selectSubtitleTrack(subtitleId: String?) {
        userChangedSubtitle = true
        val st = _uiState.value
        val trackChanged = subtitleId != st.selectedSubtitleId
        if (trackChanged) {
            cancelTrackSyncJobs()
        }
        val entry = subtitleId?.let { id -> st.subtitleTracks.firstOrNull { it.id == id } }
        val overlayActive = usesOverlaySubtitles(entry)
        val nextHlsAttached = if (st.isHls && entry != null && !entry.isExternal && !overlayActive) {
            entry.id
        } else if (st.isHls && entry != null && !entry.isExternal) {
            entry.id
        } else {
            null
        }
        _uiState.update { cur ->
            val base = if (trackChanged) cur.withResetTrackSyncState() else cur
            base.copy(
                selectedSubtitleId = subtitleId,
                hlsAttachedSubtitleId = nextHlsAttached,
                overlaySubtitleActive = overlayActive,
                overlaySubtitleError = if (trackChanged) null else cur.overlaySubtitleError,
                activeSheet = WatchPlayerSheet.NONE,
            )
        }
        if (trackChanged) {
            reloadOverlaySubtitles()
        }
    }

    fun selectPlaybackSpeed(speed: Float) {
        _uiState.update {
            it.copy(
                playbackSpeed = speed.coerceIn(0.5f, 2.0f),
            )
        }
    }

    fun setAspectMode(mode: PlayerAspectMode) {
        _uiState.update { it.copy(aspectMode = mode) }
    }

    fun cycleAspectMode(): PlayerAspectMode {
        val next = _uiState.value.aspectMode.next()
        _uiState.update { it.copy(aspectMode = next) }
        return next
    }

    fun setAudioBoostDb(db: Int) {
        val clamped = db.coerceIn(0, 12)
        _uiState.update { it.copy(audioBoostDb = clamped) }
        showToast(if (clamped > 0) "Audio boost +$clamped dB" else "Audio boost off")
    }

    fun setSleepTimer(preset: SleepTimerPreset) {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        when (preset) {
            SleepTimerPreset.OFF -> {
                _uiState.update { it.copy(sleepTimerPreset = SleepTimerPreset.OFF, sleepTimerRemainingSec = null) }
                showToast("Sleep timer off")
            }
            SleepTimerPreset.END_OF_EPISODE -> {
                _uiState.update {
                    it.copy(
                        sleepTimerPreset = SleepTimerPreset.END_OF_EPISODE,
                        sleepTimerRemainingSec = null,
                    )
                }
                showToast("Will pause at end of episode")
            }
            else -> {
                val totalSec = (preset.durationMinutes ?: 15) * 60
                _uiState.update {
                    it.copy(
                        sleepTimerPreset = preset,
                        sleepTimerRemainingSec = totalSec,
                    )
                }
                showToast("Sleep timer set for ${preset.label}")
                sleepTimerJob = viewModelScope.launch {
                    var rem = totalSec
                    while (rem > 0) {
                        delay(1_000L)
                        rem--
                        _uiState.update { it.copy(sleepTimerRemainingSec = rem) }
                    }
                    _uiState.update {
                        it.copy(
                            sleepTimerPreset = SleepTimerPreset.OFF,
                            sleepTimerRemainingSec = null,
                        )
                    }
                    showToast("Sleep timer paused playback")
                    _events.tryEmit(WatchPlayerEvent.SleepTimerPause)
                }
            }
        }
    }

    fun setSubtitleFontSize(preset: String) {
        val clean = preset.trim().lowercase().takeIf { it in setOf("small", "medium", "large", "xl") } ?: "medium"
        _uiState.update { it.copy(subtitleFontSize = clean) }
        viewModelScope.launch {
            prefs?.setSubtitleStyle(fontSize = clean)
        }
    }

    fun setSubtitleBgOpacity(alpha: Int) {
        val clean = alpha.coerceIn(0, 255)
        _uiState.update { it.copy(subtitleBgOpacity = clean) }
        viewModelScope.launch {
            prefs?.setSubtitleStyle(bgOpacity = clean)
        }
    }

    fun toggleCaptions() {
        val st = _uiState.value
        if (st.selectedSubtitleId != null) {
            lastNonNullSubtitleId = st.selectedSubtitleId
            selectSubtitleTrack(null)
            showToast("Subtitles off")
        } else {
            val target = lastNonNullSubtitleId?.takeIf { id -> st.subtitleTracks.any { it.id == id } }
                ?: st.subtitleTracks.firstOrNull { it.isDefault }?.id
                ?: st.subtitleTracks.firstOrNull()?.id
            if (target != null) {
                selectSubtitleTrack(target)
                val lbl = st.subtitleTracks.firstOrNull { it.id == target }?.label ?: "On"
                showToast("Subtitles: $lbl")
            } else {
                showToast("No subtitle tracks available")
            }
        }
    }

    fun selectMediaSource(mediaSourceId: String) {
        val st = _uiState.value
        if (st.isOffline || mediaSourceId.isBlank() || mediaSourceId == st.mediaSourceId) {
            _uiState.update { it.copy(activeSheet = WatchPlayerSheet.NONE) }
            return
        }
        val resumeMs = latestPositionMs.coerceAtLeast(0L)
        _uiState.update { it.copy(activeSheet = WatchPlayerSheet.NONE) }
        loadItem(
            jellyfinItemId = st.jellyfinItemId.takeIf { it.isNotBlank() } ?: initialJellyfinItemId,
            tmdbId = initialTmdbId,
            mediaType = st.mediaType,
            season = initialSeason,
            episode = initialEpisode,
            preferOffline = false,
            forceRefresh = true,
            overrideStartPositionMs = resumeMs,
            autoPlayOnLoad = st.isPlaying,
            overrideMediaSourceId = mediaSourceId,
        )
    }

    private fun activeSubtitleIndexOrNull(st: WatchPlayerUiState = _uiState.value): Int? {
        return st.selectedSubtitleId?.removePrefix("sub:")?.toIntOrNull()
    }

    private fun mapServerSubtitleTracks(tracks: List<WatchSubtitleTrack>): List<PlayerSubtitleEntry> {
        return tracks.map { sub ->
            PlayerSubtitleEntry(
                id = "sub:${sub.index}",
                label = sub.displayTitle.ifBlank { sub.language.uppercase().ifBlank { "Subtitle ${sub.index}" } },
                language = sub.language,
                uri = playerRepo.resolveTailscaleUrl(sub.deliveryUrl),
                format = "vtt",
                isExternal = sub.isExternal,
                isDefault = sub.isDefault,
                isForced = sub.isForced,
            )
        }
    }

    fun adjustSubtitleOffset(deltaSeconds: Double) {
        val deltaMs = kotlin.math.round(deltaSeconds * 1000.0).toLong()
        nudgeSubtitleOffsetMs(deltaMs)
    }

    fun nudgeSubtitleOffsetMs(deltaMs: Long) {
        val st = _uiState.value
        if (st.selectedSubtitleId == null) {
            showToast("Select a subtitle track first")
            return
        }
        if (!st.overlaySubtitleActive) {
            showToast("Live offset requires a text/sidecar subtitle")
            return
        }
        val nextMs = (st.subtitleOffsetMs + deltaMs).coerceIn(
            WatchPlayerHelpers.SUBTITLE_OFFSET_MIN_MS,
            WatchPlayerHelpers.SUBTITLE_OFFSET_MAX_MS,
        )
        scheduleLiveSubtitleOffsetMs(nextMs, debounceMs = 0L, showToastOnApply = true)
    }

    fun resetSubtitleOffset() {
        val st = _uiState.value
        if (!st.overlaySubtitleActive) {
            showToast("Live offset requires a text/sidecar subtitle")
            return
        }
        scheduleLiveSubtitleOffsetMs(0L, debounceMs = 0L, showToastOnApply = true)
    }

    fun applyHeardItNowCue(cue: WatchSubtitleCue) {
        val st = _uiState.value
        if (!st.overlaySubtitleActive) {
            showToast("Live offset requires a text/sidecar subtitle")
            return
        }
        val curPosMs = latestPositionMs.coerceAtLeast(0L)
        val targetMs = WatchPlayerHelpers.computeHeardItNowOffsetMs(
            currentPlaybackMs = curPosMs,
            cueStartMs = cue.startMs,
        )
        scheduleLiveSubtitleOffsetMs(targetMs, debounceMs = 0L, showToastOnApply = true)
    }

    private fun scheduleLiveSubtitleOffsetMs(
        targetMs: Long,
        debounceMs: Long,
        showToastOnApply: Boolean,
    ) {
        val clamped = targetMs.coerceIn(
            WatchPlayerHelpers.SUBTITLE_OFFSET_MIN_MS,
            WatchPlayerHelpers.SUBTITLE_OFFSET_MAX_MS,
        )
        // Zero-reload in-memory WebVTT overlay: offset updates instantaneously without touching ExoPlayer or SyncPlay
        subtitleOffsetJob?.cancel()
        _uiState.update { cur ->
            cur.copy(
                subtitleOffsetMs = clamped,
                subtitleOffsetSeconds = clamped / 1000.0,
            )
        }
        if (showToastOnApply) {
            if (debounceMs > 0L) {
                subtitleOffsetJob = viewModelScope.launch {
                    delay(debounceMs)
                    showToast("Subtitle sync: ${WatchPlayerHelpers.formatSubtitleOffsetShort(clamped)}")
                }
            } else {
                showToast("Subtitle sync: ${WatchPlayerHelpers.formatSubtitleOffsetShort(clamped)}")
            }
        }
    }

    fun openSubtitleSync() {
        val st = _uiState.value
        if (st.isOffline || st.jellyfinItemId.isBlank() || st.selectedSubtitleId == null) return
        val selectedEntry = st.subtitleTracks.firstOrNull { it.id == st.selectedSubtitleId }
        _uiState.update {
            it.copy(
                activeSheet = WatchPlayerSheet.TRACKS,
                subtitleSearchOpen = false,
                subtitleSyncOpen = true,
                subtitleCanWriteFile = selectedEntry?.isExternal == true,
                subtitleCanShiftFile = selectedEntry?.isExternal == true,
            )
        }
        refreshSubtitleCues()
    }

    fun closeSubtitleSync() {
        subtitleCuesJob?.cancel()
        _uiState.update {
            it.copy(
                subtitleSyncOpen = false,
                subtitleCuesLoading = false,
            )
        }
    }

    fun refreshSubtitleCues() {
        val st = _uiState.value
        val itemId = st.jellyfinItemId.trim()
        val expectedSubId = st.selectedSubtitleId
        val subIdx = activeSubtitleIndexOrNull(st)
        if (st.isOffline || itemId.isEmpty() || subIdx == null || expectedSubId == null) return

        // Center the cue window around the file-time corresponding to current playback position
        val curPosMs = latestPositionMs.coerceAtLeast(0L)
        val queryPosMs = (curPosMs - st.subtitleOffsetMs).coerceAtLeast(0L)

        subtitleCuesJob?.cancel()
        _uiState.update {
            it.copy(
                subtitleCuesLoading = true,
                subtitleCuesError = null,
            )
        }
        subtitleCuesJob = viewModelScope.launch {
            when (
                val res = playerRepo.getSubtitleCues(
                    itemId = itemId,
                    subtitleIndex = subIdx,
                    positionMs = queryPosMs,
                    windowMs = 20_000L,
                    mediaSourceId = st.mediaSourceId.takeIf { it.isNotBlank() },
                )
            ) {
                is ApiResult.Success -> {
                    val data = res.data
                    _uiState.update { cur ->
                        if (cur.jellyfinItemId.trim() != itemId || cur.selectedSubtitleId != expectedSubId) {
                            return@update cur
                        }
                        cur.copy(
                            subtitleCuesLoading = false,
                            subtitleCuesError = null,
                            subtitleCues = data.cues.take(7),
                            subtitleHasBackup = data.hasBackup,
                            subtitleCanWriteFile = data.canAutoSync ?: data.canWrite,
                            subtitleCanShiftFile = data.canShiftFile ?: data.canWrite,
                        )
                    }
                }
                is ApiResult.Error -> {
                    _uiState.update { cur ->
                        if (cur.jellyfinItemId.trim() != itemId || cur.selectedSubtitleId != expectedSubId) {
                            return@update cur
                        }
                        cur.copy(
                            subtitleCuesLoading = false,
                            subtitleCuesError = res.message,
                        )
                    }
                }
            }
        }
    }

    fun autoSyncCurrentSubtitle() {
        val st = _uiState.value
        val itemId = st.jellyfinItemId.trim()
        val expectedSubId = st.selectedSubtitleId
        val subIdx = activeSubtitleIndexOrNull(st)
        if (st.isOffline || itemId.isEmpty() || subIdx == null || expectedSubId == null || st.subtitleAutoSyncBusy) return

        subtitleAutoSyncJob?.cancel()
        subtitleAutoSyncJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    subtitleAutoSyncBusy = true,
                    subtitleAutoSyncResultText = null,
                )
            }
            when (
                val res = playerRepo.autoSyncSubtitle(
                    itemId = itemId,
                    subtitleIndex = subIdx,
                    mediaSourceId = st.mediaSourceId.takeIf { it.isNotBlank() },
                )
            ) {
                is ApiResult.Success -> {
                    val data = res.data
                    playerRepo.clearPlaybackCache()
                    val latestCheck = _uiState.value
                    if (latestCheck.jellyfinItemId.trim() != itemId || latestCheck.selectedSubtitleId != expectedSubId) {
                        _uiState.update { it.copy(subtitleAutoSyncBusy = false) }
                        return@launch
                    }
                    val newEntries = mapServerSubtitleTracks(data.subtitleTracks)
                    val nextSelectedId = if (data.subtitleIndex >= 0) "sub:${data.subtitleIndex}" else expectedSubId
                    val bust = System.currentTimeMillis()
                    val summary = buildString {
                        append("Synced · ")
                        append(WatchPlayerHelpers.formatSubtitleOffsetMs(data.offsetMs))
                        data.framerateScale?.let { scale ->
                            if (kotlin.math.abs(scale - 1.0) >= 0.0005) {
                                append(String.format(java.util.Locale.US, " · %.3fx", scale))
                            }
                        }
                    }
                    _uiState.update { cur ->
                        if (cur.jellyfinItemId.trim() != itemId || cur.selectedSubtitleId != expectedSubId) {
                            return@update cur.copy(subtitleAutoSyncBusy = false)
                        }
                        val effTracks = if (newEntries.isNotEmpty()) newEntries else cur.subtitleTracks
                        val nextEntry = effTracks.firstOrNull { it.id == nextSelectedId }
                        cur.copy(
                            subtitleTracks = effTracks,
                            selectedSubtitleId = nextSelectedId,
                            overlaySubtitleActive = usesOverlaySubtitles(nextEntry),
                            subtitleAutoSyncBusy = false,
                            subtitleAutoSyncResultText = summary,
                            subtitleOffsetMs = 0L,
                            subtitleOffsetSeconds = 0.0,
                            subtitleHasBackup = data.hasBackup,
                            subtitleCacheBust = bust,
                        )
                    }
                    reloadOverlaySubtitles(forceReload = true)
                    showToast(summary)
                    if (_uiState.value.subtitleSyncOpen) {
                        refreshSubtitleCues()
                    }
                }
                is ApiResult.Error -> {
                    _uiState.update { cur ->
                        if (cur.jellyfinItemId.trim() != itemId || cur.selectedSubtitleId != expectedSubId) {
                            return@update cur.copy(subtitleAutoSyncBusy = false)
                        }
                        cur.copy(subtitleAutoSyncBusy = false)
                    }
                    showToast(res.message)
                }
            }
        }
    }

    fun saveSubtitleOffsetToFile() {
        val st = _uiState.value
        val itemId = st.jellyfinItemId.trim()
        val expectedSubId = st.selectedSubtitleId
        val subIdx = activeSubtitleIndexOrNull(st)
        val offsetMs = st.subtitleOffsetMs
        if (st.isOffline || itemId.isEmpty() || subIdx == null || expectedSubId == null || offsetMs == 0L || st.subtitleSaveBusy) return

        subtitleSaveJob?.cancel()
        subtitleSaveJob = viewModelScope.launch {
            _uiState.update { it.copy(subtitleSaveBusy = true) }
            when (
                val res = playerRepo.shiftSubtitleFile(
                    itemId = itemId,
                    subtitleIndex = subIdx,
                    offsetMs = offsetMs,
                    mediaSourceId = st.mediaSourceId.takeIf { it.isNotBlank() },
                )
            ) {
                is ApiResult.Success -> {
                    val data = res.data
                    playerRepo.clearPlaybackCache()
                    val latestCheck = _uiState.value
                    if (latestCheck.jellyfinItemId.trim() != itemId || latestCheck.selectedSubtitleId != expectedSubId) {
                        _uiState.update { it.copy(subtitleSaveBusy = false) }
                        return@launch
                    }
                    val newEntries = mapServerSubtitleTracks(data.subtitleTracks)
                    val nextSelectedId = if (data.subtitleIndex >= 0) "sub:${data.subtitleIndex}" else expectedSubId
                    val bust = System.currentTimeMillis()
                    _uiState.update { cur ->
                        if (cur.jellyfinItemId.trim() != itemId || cur.selectedSubtitleId != expectedSubId) {
                            return@update cur.copy(subtitleSaveBusy = false)
                        }
                        val effTracks = if (newEntries.isNotEmpty()) newEntries else cur.subtitleTracks
                        val nextEntry = effTracks.firstOrNull { it.id == nextSelectedId }
                        cur.copy(
                            subtitleTracks = effTracks,
                            selectedSubtitleId = nextSelectedId,
                            overlaySubtitleActive = usesOverlaySubtitles(nextEntry),
                            subtitleSaveBusy = false,
                            subtitleOffsetMs = 0L,
                            subtitleOffsetSeconds = 0.0,
                            subtitleHasBackup = data.hasBackup,
                            subtitleAutoSyncResultText = "Saved ${WatchPlayerHelpers.formatSubtitleOffsetMs(data.offsetMs)} to file",
                            subtitleCacheBust = bust,
                        )
                    }
                    reloadOverlaySubtitles(forceReload = true)
                    showToast("Saved ${WatchPlayerHelpers.formatSubtitleOffsetShort(data.offsetMs)} to .srt")
                    if (_uiState.value.subtitleSyncOpen) {
                        refreshSubtitleCues()
                    }
                }
                is ApiResult.Error -> {
                    _uiState.update { cur ->
                        if (cur.jellyfinItemId.trim() != itemId || cur.selectedSubtitleId != expectedSubId) {
                            return@update cur.copy(subtitleSaveBusy = false)
                        }
                        cur.copy(subtitleSaveBusy = false)
                    }
                    showToast(res.message)
                }
            }
        }
    }

    fun restoreSubtitleBackup() {
        val st = _uiState.value
        val itemId = st.jellyfinItemId.trim()
        val expectedSubId = st.selectedSubtitleId
        val subIdx = activeSubtitleIndexOrNull(st)
        if (st.isOffline || itemId.isEmpty() || subIdx == null || expectedSubId == null || st.subtitleRestoreBusy) return

        subtitleRestoreJob?.cancel()
        subtitleRestoreJob = viewModelScope.launch {
            _uiState.update { it.copy(subtitleRestoreBusy = true) }
            when (
                val res = playerRepo.restoreSubtitleFile(
                    itemId = itemId,
                    subtitleIndex = subIdx,
                    mediaSourceId = st.mediaSourceId.takeIf { it.isNotBlank() },
                )
            ) {
                is ApiResult.Success -> {
                    val data = res.data
                    playerRepo.clearPlaybackCache()
                    val latestCheck = _uiState.value
                    if (latestCheck.jellyfinItemId.trim() != itemId || latestCheck.selectedSubtitleId != expectedSubId) {
                        _uiState.update { it.copy(subtitleRestoreBusy = false) }
                        return@launch
                    }
                    val newEntries = mapServerSubtitleTracks(data.subtitleTracks)
                    val nextSelectedId = if (data.subtitleIndex >= 0) "sub:${data.subtitleIndex}" else expectedSubId
                    val bust = System.currentTimeMillis()
                    _uiState.update { cur ->
                        if (cur.jellyfinItemId.trim() != itemId || cur.selectedSubtitleId != expectedSubId) {
                            return@update cur.copy(subtitleRestoreBusy = false)
                        }
                        val effTracks = if (newEntries.isNotEmpty()) newEntries else cur.subtitleTracks
                        val nextEntry = effTracks.firstOrNull { it.id == nextSelectedId }
                        cur.copy(
                            subtitleTracks = effTracks,
                            selectedSubtitleId = nextSelectedId,
                            overlaySubtitleActive = usesOverlaySubtitles(nextEntry),
                            subtitleRestoreBusy = false,
                            subtitleOffsetMs = 0L,
                            subtitleOffsetSeconds = 0.0,
                            subtitleHasBackup = data.hasBackup,
                            subtitleAutoSyncResultText = "Restored original (.orig)",
                            subtitleCacheBust = bust,
                        )
                    }
                    reloadOverlaySubtitles(forceReload = true)
                    showToast("Restored original subtitle (.orig)")
                    if (_uiState.value.subtitleSyncOpen) {
                        refreshSubtitleCues()
                    }
                }
                is ApiResult.Error -> {
                    _uiState.update { cur ->
                        if (cur.jellyfinItemId.trim() != itemId || cur.selectedSubtitleId != expectedSubId) {
                            return@update cur.copy(subtitleRestoreBusy = false)
                        }
                        cur.copy(subtitleRestoreBusy = false)
                    }
                    showToast(res.message)
                }
            }
        }
    }

    fun setControlsVisible(visible: Boolean) {
        _uiState.update { it.copy(controlsVisible = visible) }
    }

    fun toggleControlsVisible() {
        _uiState.update { it.copy(controlsVisible = !it.controlsVisible) }
    }

    fun toggleLock() {
        _uiState.update {
            val nextLocked = !it.isLocked
            it.copy(
                isLocked = nextLocked,
                activeSheet = WatchPlayerSheet.NONE,
                controlsVisible = !nextLocked,
            )
        }
    }

    fun openSheet(sheet: WatchPlayerSheet) {
        _uiState.update {
            it.copy(
                activeSheet = sheet,
                controlsVisible = true,
                subtitleSearchOpen = if (sheet == WatchPlayerSheet.TRACKS) it.subtitleSearchOpen else false,
                subtitleSyncOpen = if (sheet == WatchPlayerSheet.TRACKS) it.subtitleSyncOpen else false,
            )
        }
        if (sheet == WatchPlayerSheet.SYNCPLAY && !syncPlayState.value.joined) {
            syncPlayManager.refreshOpenGroups()
        }
    }

    fun closeSheet() {
        subtitleSearchJob?.cancel()
        subtitleCuesJob?.cancel()
        _uiState.update {
            it.copy(
                activeSheet = WatchPlayerSheet.NONE,
                subtitleSearchOpen = false,
                subtitleSearchLoading = false,
                subtitleSyncOpen = false,
                subtitleCuesLoading = false,
            )
        }
    }

    fun openSubtitleSearch(language: String = _uiState.value.subtitleSearchLanguage) {
        val st = _uiState.value
        val itemId = st.jellyfinItemId.trim()
        if (st.isOffline || itemId.isEmpty()) return
        val lang = language.trim().lowercase().ifBlank { "eng" }
        subtitleSearchJob?.cancel()
        _uiState.update {
            it.copy(
                subtitleSearchOpen = true,
                subtitleSearchLanguage = lang,
                subtitleSearchLoading = true,
                subtitleSearchError = null,
            )
        }
        subtitleSearchJob = viewModelScope.launch {
            when (val res = playerRepo.searchRemoteSubtitles(itemId, lang)) {
                is ApiResult.Success -> {
                    _uiState.update {
                        it.copy(
                            subtitleSearchLoading = false,
                            subtitleSearchError = null,
                            subtitleSearchResults = res.data.results,
                        )
                    }
                }
                is ApiResult.Error -> {
                    _uiState.update {
                        it.copy(
                            subtitleSearchLoading = false,
                            subtitleSearchError = res.message,
                        )
                    }
                }
            }
        }
    }

    fun closeSubtitleSearch() {
        subtitleSearchJob?.cancel()
        _uiState.update {
            it.copy(
                subtitleSearchOpen = false,
                subtitleSearchLoading = false,
                subtitleSearchError = null,
            )
        }
    }

    fun downloadRemoteSubtitle(sub: WatchRemoteSubtitle) {
        val st = _uiState.value
        val itemId = st.jellyfinItemId.trim()
        if (st.isOffline || itemId.isEmpty() || sub.id.isBlank() || st.downloadingSubtitleId != null) return

        viewModelScope.launch {
            _uiState.update { it.copy(downloadingSubtitleId = sub.id, subtitleSearchError = null) }
            when (val res = playerRepo.downloadRemoteSubtitle(itemId, sub.id)) {
                is ApiResult.Success -> {
                    playerRepo.clearPlaybackCache()
                    val latestCheck = _uiState.value
                    if (latestCheck.jellyfinItemId.trim() != itemId) {
                        _uiState.update { it.copy(downloadingSubtitleId = null) }
                        return@launch
                    }
                    val prevIds = st.subtitleTracks.map { it.id }.toSet()
                    val updatedEntries = res.data.subtitleTracks.map { tr ->
                        PlayerSubtitleEntry(
                            id = "sub:${tr.index}",
                            label = tr.displayTitle.ifBlank { tr.language.uppercase().ifBlank { "Subtitle ${tr.index}" } },
                            language = tr.language,
                            uri = playerRepo.resolveTailscaleUrl(tr.deliveryUrl),
                            format = "vtt",
                            isExternal = tr.isExternal,
                            isDefault = tr.isDefault,
                            isForced = tr.isForced,
                        )
                    }
                    val addedByIdx = res.data.addedTrackIndex?.takeIf { it >= 0 }?.let { idx ->
                        updatedEntries.firstOrNull { it.id == "sub:$idx" }
                    }
                    val newlyAdded = addedByIdx
                        ?: updatedEntries.firstOrNull { it.id !in prevIds && it.isExternal }
                        ?: updatedEntries.firstOrNull { it.id !in prevIds }
                        ?: updatedEntries.lastOrNull { it.isExternal }
                    cancelTrackSyncJobs()
                    val bust = System.currentTimeMillis()
                    _uiState.update { cur ->
                        if (cur.jellyfinItemId.trim() != itemId) {
                            return@update cur.copy(downloadingSubtitleId = null)
                        }
                        val nextTracks = if (updatedEntries.isNotEmpty()) updatedEntries else cur.subtitleTracks
                        val nextSelected = newlyAdded?.id
                            ?: res.data.addedTrackIndex?.takeIf { it >= 0 }?.let { "sub:$it" }
                            ?: cur.selectedSubtitleId
                        val nextEntry = nextTracks.firstOrNull { it.id == nextSelected }
                        cur.withResetTrackSyncState().copy(
                            subtitleTracks = nextTracks,
                            selectedSubtitleId = nextSelected,
                            overlaySubtitleActive = usesOverlaySubtitles(nextEntry),
                            subtitleCacheBust = bust,
                            downloadingSubtitleId = null,
                            subtitleSearchOpen = false,
                            activeSheet = WatchPlayerSheet.NONE,
                        )
                    }
                    reloadOverlaySubtitles(forceReload = true)
                    showToast("Subtitle downloaded")
                }
                is ApiResult.Error -> {
                    _uiState.update { cur ->
                        if (cur.jellyfinItemId.trim() != itemId) {
                            return@update cur.copy(downloadingSubtitleId = null)
                        }
                        cur.copy(
                            downloadingSubtitleId = null,
                            subtitleSearchError = res.message,
                        )
                    }
                }
            }
        }
    }

    fun dismissNextEpisode() {
        nextEpCountdownJob?.cancel()
        _uiState.update {
            it.copy(
                nextEpisodeDismissed = true,
                nextEpisodeCountdownSec = null,
                showNextEpisodeCard = false,
            )
        }
    }

    fun dismissSegment(segmentKey: String) {
        if (segmentKey.isBlank()) return
        _uiState.update { cur ->
            cur.copy(dismissedSegmentKeys = cur.dismissedSegmentKeys + segmentKey)
        }
    }

    fun playNextEpisodeNow() {
        nextEpCountdownJob?.cancel()
        val next = _uiState.value.nextEpisode ?: return
        if (next.jellyfinItemId.isBlank()) return
        reportStopSync()
        if (syncPlayState.value.joined) {
            syncPlayManager.queueItemInGroup(next.jellyfinItemId, 0L)
            return
        }
        loadItem(
            jellyfinItemId = next.jellyfinItemId,
            tmdbId = null,
            mediaType = "episode",
            season = next.seasonNumber,
            episode = next.episodeNumber,
            preferOffline = false,
        )
    }

    // ------------------------------------------------------------------ SyncPlay actions

    fun refreshSyncPlayGroups() {
        syncPlayManager.refreshOpenGroups()
    }

    fun createSyncPlayGroup() {
        val st = _uiState.value
        if (st.jellyfinItemId.isBlank()) {
            showToast("Video is still loading…")
            return
        }
        syncPlayManager.createGroupForCurrentItem(
            itemId = st.jellyfinItemId,
            positionMs = latestPositionMs,
            mediaSourceId = st.mediaSourceId,
        )
    }

    fun joinSyncPlayGroup(groupId: String) {
        syncPlayManager.joinGroup(groupId)
    }

    fun queueCurrentItemInSyncPlay() {
        val st = _uiState.value
        if (st.jellyfinItemId.isBlank()) return
        syncPlayManager.queueItemInGroup(st.jellyfinItemId, latestPositionMs)
    }

    fun leaveSyncPlayGroup(showToast: Boolean = true) {
        syncPlayManager.leaveGroup(disconnectSocket = true, showLeaveToast = showToast)
    }

    fun onSyncPlayConnectivityCheck() {
        syncPlayManager.onNetworkAvailable()
    }

    fun requestSyncPlayTogglePlayPause() {
        syncPlayManager.requestTogglePlayPause()
    }

    fun requestSyncPlaySeek(targetPositionMs: Long) {
        val safePos = targetPositionMs.coerceAtLeast(0L)
        hasPlaybackStartedOrSeeked = true
        pendingInitialSeekMs = 0L
        latestPositionMs = safePos
        _playbackTick.value = _playbackTick.value.copy(positionMs = safePos)
        syncPlayManager.requestSeek(safePos)
    }

    fun onSyncPlayExoState(
        isReady: Boolean,
        isBuffering: Boolean,
        isPlaying: Boolean,
        positionMs: Long,
    ) {
        syncPlayManager.onExoStateChanged(
            isReady = isReady,
            isBuffering = isBuffering,
            isPlaying = isPlaying,
            positionMs = positionMs,
        )
    }

    fun onSyncPlaySeekApplied(isReady: Boolean, positionMs: Long) {
        syncPlayManager.onProgrammaticSeekApplied(isReady = isReady, positionMs = positionMs)
    }

    fun onSyncPlayPositionTick(
        positionMs: Long,
        durationMs: Long,
        isPlaying: Boolean,
        isBuffering: Boolean,
        isScrubbing: Boolean,
    ) {
        syncPlayManager.onPositionTick(
            positionMs = positionMs,
            durationMs = durationMs,
            isPlaying = isPlaying,
            isBuffering = isBuffering,
            isScrubbing = isScrubbing,
        )
    }

    fun castToTv(
        sessionId: String? = null,
        deviceName: String? = null,
        startSyncPlay: Boolean = false,
        syncPlayGroupId: String? = null,
    ) {
        val st = _uiState.value
        if (st.castingToTv || st.jellyfinItemId.isBlank()) return
        val effectiveGroupId = syncPlayGroupId?.takeIf { it.isNotBlank() }
            ?: if (startSyncPlay) syncPlayState.value.groupId?.takeIf { it.isNotBlank() } else null
        val targetLabel = deviceName?.takeIf { it.isNotBlank() } ?: "Lumio Arc 7"
        if (sessionId == PROJECTOR_WAKE_SESSION_ID) {
            showToast(
                if (startSyncPlay) "Waking $targetLabel + SyncPlay…"
                else "Waking $targetLabel & launching Jellyfin…",
            )
        }
        viewModelScope.launch {
            _uiState.update { it.copy(castingToTv = true) }
            val posTicks = WatchPlayerHelpers.msToTicks(latestPositionMs)
            val res = playerRepo.handoffToTv(
                jellyfinItemId = st.jellyfinItemId,
                mediaType = st.mediaType,
                title = st.title,
                positionTicks = posTicks,
                sessionId = sessionId,
                deviceName = deviceName,
                startSyncPlay = startSyncPlay,
                syncPlayGroupId = effectiveGroupId,
            )
            when (res) {
                is ApiResult.Success -> {
                    val dev = res.data.device?.takeIf { it.isNotBlank() } ?: deviceName ?: "TV"
                    val msg = if (res.data.syncPlay?.dispatched == true) {
                        "Handed off to $dev + SyncPlay"
                    } else {
                        "Handed off to $dev"
                    }
                    showToast(msg)
                    _uiState.update { it.copy(castingToTv = false) }
                    syncPlayManager.leaveGroup(disconnectSocket = true, showLeaveToast = false)
                    reportStopSync()
                    _events.tryEmit(WatchPlayerEvent.HandedOffToTv)
                }
                is ApiResult.Error -> {
                    _uiState.update { it.copy(castingToTv = false) }
                    showToast(res.message)
                }
            }
        }
    }

    fun showCastMessage(message: String) {
        showToast(message)
    }

    fun reportStopSync(explicitPositionMs: Long? = null, completed: Boolean = false) {
        val st = _uiState.value
        val effectiveCompleted = completed || st.isEnded
        val rawPosMs = if (explicitPositionMs != null && explicitPositionMs > 0L) {
            hasPlaybackStartedOrSeeked = true
            latestPositionMs = explicitPositionMs
            explicitPositionMs
        } else {
            latestPositionMs
        }
        val durMs = st.durationMs.takeIf { it > 0L } ?: st.runtimeMs
        val posMs = if (effectiveCompleted && durMs > 0L) durMs else rawPosMs
        if (st.jellyfinItemId.isBlank()) return
        if (!effectiveCompleted && !canPersistPosition(st, posMs)) return
        // Never allow ON_STOP/onDispose/onCleared to overwrite an already-flushed STATE_ENDED completion
        if (lastStopReportedItemId == st.jellyfinItemId && lastStopReportedCompleted && !effectiveCompleted) {
            return
        }
        // Dedupe back-to-back stop reports for the same item & position (e.g. ON_STOP -> onDispose -> onCleared)
        if (lastStopReportedItemId == st.jellyfinItemId &&
            lastStopReportedCompleted == effectiveCompleted &&
            lastStopReportedPosMs >= 0L &&
            (effectiveCompleted || kotlin.math.abs(posMs - lastStopReportedPosMs) < 1_000L)
        ) {
            return
        }
        lastStopReportedItemId = st.jellyfinItemId
        lastStopReportedPosMs = posMs
        lastStopReportedCompleted = effectiveCompleted
        persistSnapshot(
            st = st,
            positionMs = posMs,
            event = "stop",
            isPaused = false,
            completed = effectiveCompleted,
        )
    }

    private fun persistCurrentPosition(event: String, isPaused: Boolean, completed: Boolean = false) {
        val st = _uiState.value
        val posMs = latestPositionMs
        if (!completed && !canPersistPosition(st, posMs)) return
        persistSnapshot(st, positionMs = posMs, event = event, isPaused = isPaused, completed = completed)
    }

    private fun persistSnapshot(
        st: WatchPlayerUiState,
        positionMs: Long,
        event: String,
        isPaused: Boolean,
        completed: Boolean = false,
    ) {
        val durMs = st.durationMs.takeIf { it > 0L } ?: st.runtimeMs
        val effectivePosMs = if (completed && durMs > 0L) durMs else positionMs.coerceAtLeast(0L)
        val posTicks = WatchPlayerHelpers.msToTicks(effectivePosMs)
        val runTicks = WatchPlayerHelpers.msToTicks(durMs)

        val syncJob = if (st.isOffline) {
            downloadManager.updateOfflineResume(
                jellyfinItemId = st.jellyfinItemId,
                positionTicks = posTicks,
                runtimeTicks = runTicks,
                ended = completed,
            )
            // Best-effort sync to Jellyfin in NonCancellable application scope
            progressScope.launch {
                withContext(NonCancellable) {
                    downloadManager.syncDirtyResumePositions(onlyItemId = st.jellyfinItemId)
                }
            }
        } else {
            progressScope.launch {
                withContext(NonCancellable) {
                    sendOnlineProgressSnapshot(
                        st = st,
                        positionMs = effectivePosMs,
                        event = event,
                        isPaused = isPaused,
                        completed = completed,
                    )
                }
            }
        }

        if (event == "stop" && st.jellyfinItemId.isNotBlank()) {
            playerRepo.recordPlaybackStop(
                WatchPlaybackStopSnapshot(
                    jellyfinItemId = st.jellyfinItemId,
                    tmdbId = currentTmdbId,
                    mediaType = st.mediaType,
                    seasonNumber = currentSeasonNumber,
                    episodeNumber = currentEpisodeNumber,
                    positionTicks = if (completed) 0L else posTicks,
                    runtimeTicks = runTicks,
                    completed = completed,
                    syncJob = syncJob,
                ),
            )
        }
    }

    private suspend fun sendOnlineProgressSnapshot(
        st: WatchPlayerUiState,
        positionMs: Long,
        event: String,
        isPaused: Boolean,
        completed: Boolean = false,
    ) {
        if (st.jellyfinItemId.isBlank() || st.isOffline) return
        playerRepo.reportProgress(
            WatchProgressRequest(
                jellyfinItemId = st.jellyfinItemId,
                mediaSourceId = st.mediaSourceId.ifBlank { st.jellyfinItemId },
                playSessionId = st.playSessionId,
                positionTicks = WatchPlayerHelpers.msToTicks(positionMs),
                runtimeTicks = WatchPlayerHelpers.msToTicks(st.durationMs.takeIf { it > 0L } ?: st.runtimeMs),
                event = event,
                completed = completed,
                isPaused = isPaused,
            ),
        )
    }

    private fun startNextEpisodeCountdown() {
        nextEpCountdownJob?.cancel()
        nextEpCountdownJob = viewModelScope.launch {
            for (sec in 10 downTo 1) {
                if (_uiState.value.nextEpisodeDismissed) return@launch
                _uiState.update { it.copy(nextEpisodeCountdownSec = sec) }
                delay(1_000L)
            }
            if (!_uiState.value.nextEpisodeDismissed) {
                playNextEpisodeNow()
            }
        }
    }

    private fun showToast(message: String) {
        toastClearJob?.cancel()
        _uiState.update { it.copy(toastMessage = message) }
        toastClearJob = viewModelScope.launch {
            delay(3_000L)
            _uiState.update { it.copy(toastMessage = null) }
        }
    }

    override fun onCleared() {
        syncPlayManager.release()
        reportStopSync()
        progressSyncJob?.cancel()
        seekDebounceJob?.cancel()
        nextEpCountdownJob?.cancel()
        offlineSubtitleSyncJob?.cancel()
        cancelTrackSyncJobs()
        overlaySubtitleJob?.cancel()
        super.onCleared()
    }
}
