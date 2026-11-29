package com.neekhar.pccontrol.feature.tvremote

import android.graphics.Bitmap
import android.text.format.DateFormat
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Audiotrack
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.Forward30
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RadioButtonChecked
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material.icons.rounded.SubtitlesOff
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.PcDimens
import com.neekhar.pccontrol.core.theme.TabularNumStyle
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.LocalPcWindowInfo
import com.neekhar.pccontrol.core.ui.PcButton
import com.neekhar.pccontrol.core.ui.PcButtonVariant
import com.neekhar.pccontrol.core.ui.PcCard
import com.neekhar.pccontrol.core.ui.PcEmptyState
import com.neekhar.pccontrol.core.ui.PcErrorBanner
import com.neekhar.pccontrol.core.ui.PcIconButton
import com.neekhar.pccontrol.core.ui.PcScaffold
import com.neekhar.pccontrol.core.ui.PcTone
import com.neekhar.pccontrol.core.ui.pcPointerHand
import com.neekhar.pccontrol.core.ui.rememberAdaptiveHorizontalPadding
import com.neekhar.pccontrol.feature.seerr.SeerrItem
import com.neekhar.pccontrol.feature.seerr.SeerrStatus
import com.neekhar.pccontrol.feature.watch.player.TrickplayTileCache
import com.neekhar.pccontrol.feature.watch.player.WatchChapter
import com.neekhar.pccontrol.feature.watch.player.WatchMediaSegment
import com.neekhar.pccontrol.feature.watch.player.WatchPlayerHelpers
import com.neekhar.pccontrol.feature.watch.player.WatchRemoteSubtitle
import com.neekhar.pccontrol.feature.watch.player.WatchTrickplayInfo
import okhttp3.OkHttpClient
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private enum class ActiveTrackPicker {
    AUDIO,
    SUBTITLE,
    SPEED,
}

private data class TrackPickerOption(
    val index: Int,
    val title: String,
    val subtitle: String? = null,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TvRemoteScreen(
    viewModel: TvRemoteViewModel,
    onBack: () -> Unit,
    onOpenSeerr: () -> Unit,
    modifier: Modifier = Modifier,
    httpClient: OkHttpClient? = null,
    onOpenDetail: (mediaType: String, tmdbId: Int, seed: SeerrItem?) -> Unit = { _, _, _ -> },
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val colors = LocalPcColors.current
    val windowInfo = LocalPcWindowInfo.current
    val context = LocalContext.current
    val is24Hour = remember(context) { DateFormat.is24HourFormat(context) }
    val pullState = rememberPullToRefreshState()
    var activePicker by remember { mutableStateOf<ActiveTrackPicker?>(null) }
    var showDevicePicker by remember { mutableStateOf(false) }

    LifecycleResumeEffect(viewModel) {
        viewModel.setFullScreenActive(true)
        onPauseOrDispose {
            viewModel.setFullScreenActive(false)
        }
    }

    if (showDevicePicker) {
        TvDevicePickerSheet(
            devices = state.availableDevices,
            loading = state.loadingDevices,
            selectedSessionId = state.selectedSessionId,
            selectedDeviceName = state.selectedDeviceName,
            onSelect = { device ->
                showDevicePicker = false
                viewModel.selectDevice(device)
            },
            onRefresh = { viewModel.refreshDevices() },
            onDismiss = { showDevicePicker = false },
            title = "Switch TV",
        )
    }

    val (statusText, statusTone) = when {
        !state.loaded && state.session == null -> "Connecting…" to PcTone.Faint
        state.isPlaying && !state.isPaused -> "Playing" to PcTone.Ok
        state.isPlaying && state.isPaused -> "Paused" to PcTone.Warn
        state.connected -> "Connected · Idle" to PcTone.Dim
        else -> "Offline" to PcTone.Faint
    }

    val useTwoPane = windowInfo.useTwoPane
    val horizontalPad = rememberAdaptiveHorizontalPadding(
        maxWidth = if (useTwoPane) 1040.dp else 680.dp,
    )

    PcScaffold(
        modifier = modifier,
        title = state.deviceName,
        statusText = statusText,
        statusTone = statusTone,
        showStatusDot = true,
        onBack = onBack,
        collapsing = false,
        actions = {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(PcDimens.RadiusPill))
                    .background(colors.surfaceRaised)
                    .border(0.5.dp, colors.hairline, RoundedCornerShape(PcDimens.RadiusPill))
                    .pcPointerHand()
                    .clickable {
                        viewModel.refreshDevices()
                        showDevicePicker = true
                    }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Tv,
                    contentDescription = "Switch TV",
                    tint = if (state.connected) colors.accent else colors.textDim,
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    text = if (state.availableDevices.size > 1) {
                        "${state.availableDevices.size} TVs"
                    } else {
                        "Devices"
                    },
                    color = colors.text,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        },
    ) { innerPadding ->
        val topPad = innerPadding.calculateTopPadding()
        PullToRefreshBox(
            isRefreshing = state.refreshing,
            onRefresh = { viewModel.refreshNow(userInitiated = true) },
            state = pullState,
            indicator = {
                PullToRefreshDefaults.Indicator(
                    state = pullState,
                    isRefreshing = state.refreshing,
                    containerColor = colors.surfaceRaised,
                    color = colors.accent,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = topPad),
                )
            },
            modifier = Modifier.fillMaxSize(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(
                        start = horizontalPad,
                        end = horizontalPad,
                        top = topPad + 4.dp,
                        bottom = PcDimens.Space4,
                    ),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                if (!state.commandError.isNullOrBlank()) {
                    PcErrorBanner(
                        title = "TV Remote",
                        message = state.commandError,
                        tone = PcTone.Warn,
                    )
                }

                val session = state.session
                val nowPlaying = session?.nowPlaying
                when {
                    !state.loaded && session == null -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 80.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator(
                                color = colors.accent,
                                strokeWidth = 2.5.dp,
                                modifier = Modifier.size(28.dp),
                            )
                        }
                    }

                    session == null || !session.connected -> {
                        if (!state.error.isNullOrBlank()) {
                            PcErrorBanner(
                                title = "Can't reach Jellyfin",
                                message = state.error,
                                tone = PcTone.Bad,
                                actionLabel = "Retry",
                                onAction = { viewModel.refreshNow(userInitiated = true) },
                            )
                        } else {
                            PcCard {
                                PcEmptyState(
                                    icon = Icons.Rounded.Tv,
                                    title = "${state.deviceName} isn't connected",
                                    body = "Open Jellyfin on any TV to control playback from here.",
                                    action = {
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            PcButton(
                                                label = "Switch TV",
                                                onClick = {
                                                    viewModel.refreshDevices()
                                                    showDevicePicker = true
                                                },
                                                variant = PcButtonVariant.Subtle,
                                                icon = Icons.Rounded.Tv,
                                            )
                                            PcButton(
                                                label = "Retry",
                                                onClick = { viewModel.refreshNow(userInitiated = true) },
                                                variant = PcButtonVariant.Subtle,
                                                icon = Icons.Rounded.Refresh,
                                            )
                                        }
                                    },
                                )
                            }
                        }
                    }

                    !session.isPlaying || nowPlaying == null -> {
                        PcCard {
                            PcEmptyState(
                                icon = Icons.Rounded.Tv,
                                title = "Nothing playing on ${state.deviceName}",
                                body = "Pick something from Watch to start playing on your TV.",
                                action = {
                                    PcButton(
                                        label = "Browse Watch",
                                        onClick = onOpenSeerr,
                                        variant = PcButtonVariant.Primary,
                                        icon = Icons.Rounded.Movie,
                                    )
                                },
                            )
                        }
                        if (TvRemoteFormatters.isVolumeSupported(session)) {
                            TvVolumeCard(
                                session = session,
                                onVolumeDown = viewModel::volumeDown,
                                onToggleMute = viewModel::toggleMute,
                                onVolumeUp = viewModel::volumeUp,
                            )
                        }
                    }

                    else -> {
                        val posterUrl = viewModel.resolveImageUrl(nowPlaying.posterUrl)
                        val detailTarget = TvRemoteFormatters.detailRouteTarget(nowPlaying)
                        val openItemDetail: (() -> Unit)? = detailTarget?.let { (mediaType, tmdbId) ->
                            {
                                val seed = SeerrItem(
                                    id = tmdbId,
                                    mediaType = mediaType,
                                    title = TvRemoteFormatters.primaryTitle(nowPlaying),
                                    year = nowPlaying.year,
                                    poster = posterUrl,
                                    backdrop = viewModel.resolveImageUrl(nowPlaying.backdropUrl),
                                    jellyfinItemId = nowPlaying.seriesId ?: nowPlaying.itemId.takeIf { it.isNotBlank() },
                                    status = SeerrStatus.AVAILABLE,
                                )
                                onOpenDetail(mediaType, tmdbId, seed)
                            }
                        }

                        val trickplay = state.resolvedTrickplay
                        val trickplayCache = remember(nowPlaying.itemId, trickplay?.tileUrlTemplate, httpClient) {
                            TrickplayTileCache(httpClient = httpClient)
                        }
                        DisposableEffect(trickplayCache) {
                            onDispose { trickplayCache.clear() }
                        }

                        val durationSec = state.durationSeconds.roundToLong().coerceAtLeast(0L)
                        val displayedSec = state.displayedPositionSeconds
                            .roundToLong()
                            .coerceIn(0L, durationSec.coerceAtLeast(0L))

                        val endsAtText = remember(
                            displayedSec,
                            durationSec,
                            state.clockEpochMs / 15_000L,
                            is24Hour,
                            state.effectivePlaybackRate,
                        ) {
                            TvRemoteFormatters.formatEndsAt(
                                positionSeconds = displayedSec,
                                durationSeconds = durationSec,
                                nowEpochMs = state.clockEpochMs,
                                is24Hour = is24Hour,
                                playbackRate = state.effectivePlaybackRate,
                            )
                        }

                        if (useTwoPane) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(24.dp),
                                verticalAlignment = Alignment.Top,
                            ) {
                                // Left pane: Poster + Metadata + Active Skip Segment
                                Column(
                                    modifier = Modifier.weight(0.42f),
                                    verticalArrangement = Arrangement.spacedBy(14.dp),
                                ) {
                                    TvMediaHeroSection(
                                        nowPlaying = nowPlaying,
                                        posterUrl = posterUrl,
                                        durationSeconds = durationSec,
                                        activeChapterTitle = state.activeChapterTitle,
                                        posterWidth = 128.dp,
                                        verticalLayout = true,
                                        onOpenDetail = openItemDetail,
                                    )
                                    TvSkipSegmentBanner(
                                        itemId = nowPlaying.itemId,
                                        activeSegment = state.activeSegment,
                                        onSkip = { seg -> viewModel.seekToPositionMs(seg.endMs) },
                                    )
                                }

                                // Right pane: Scrubber + Transport + Stop + Tracks/Speed + Volume
                                Column(
                                    modifier = Modifier.weight(0.58f),
                                    verticalArrangement = Arrangement.spacedBy(16.dp),
                                ) {
                                    TvScrubberSection(
                                        displayedPositionSeconds = state.displayedPositionSeconds,
                                        durationSeconds = state.durationSeconds,
                                        canSeek = session.canSeek,
                                        showRemainingTime = state.showRemainingTime,
                                        endsAtText = endsAtText,
                                        chapters = state.chapters,
                                        trickplay = trickplay,
                                        tileCache = trickplayCache,
                                        onScrubChange = viewModel::onScrubChange,
                                        onScrubCommit = viewModel::onScrubCommit,
                                        onSeekToSeconds = { sec ->
                                            viewModel.seekToPositionMs((sec * 1_000.0).roundToLong())
                                        },
                                        onToggleTimeMode = viewModel::toggleTimeDisplayMode,
                                    )
                                    TvTransportSection(
                                        session = session,
                                        skipNavMode = state.skipNavMode,
                                        chapters = state.chapters,
                                        displayedPositionMs = state.displayedPositionMs,
                                        effectivePlaybackRate = state.effectivePlaybackRate,
                                        onPreviousTrack = viewModel::previousTrack,
                                        onNextTrack = viewModel::nextTrack,
                                        onPreviousChapter = viewModel::previousChapter,
                                        onNextChapter = viewModel::nextChapter,
                                        onSeekRelative = viewModel::seekRelative,
                                        onTogglePlayPause = viewModel::togglePlayPause,
                                        onOpenSpeed = { activePicker = ActiveTrackPicker.SPEED },
                                        onStop = viewModel::stop,
                                    )
                                    TvTracksRow(
                                        session = session,
                                        subtitleSearchAvailable = state.subtitleSearchAvailable,
                                        onOpenAudio = { activePicker = ActiveTrackPicker.AUDIO },
                                        onOpenSubtitles = {
                                            viewModel.closeSubtitleSearch()
                                            activePicker = ActiveTrackPicker.SUBTITLE
                                        },
                                    )
                                    if (TvRemoteFormatters.isVolumeSupported(session)) {
                                        TvVolumeCard(
                                            session = session,
                                            onVolumeDown = viewModel::volumeDown,
                                            onToggleMute = viewModel::toggleMute,
                                            onVolumeUp = viewModel::volumeUp,
                                        )
                                    }
                                }
                            }
                        } else {
                            // Compact / Medium single-column layout
                            TvMediaHeroSection(
                                nowPlaying = nowPlaying,
                                posterUrl = posterUrl,
                                durationSeconds = durationSec,
                                activeChapterTitle = state.activeChapterTitle,
                                posterWidth = 100.dp,
                                verticalLayout = false,
                                onOpenDetail = openItemDetail,
                            )

                            TvScrubberSection(
                                displayedPositionSeconds = state.displayedPositionSeconds,
                                durationSeconds = state.durationSeconds,
                                canSeek = session.canSeek,
                                showRemainingTime = state.showRemainingTime,
                                endsAtText = endsAtText,
                                chapters = state.chapters,
                                trickplay = trickplay,
                                tileCache = trickplayCache,
                                onScrubChange = viewModel::onScrubChange,
                                onScrubCommit = viewModel::onScrubCommit,
                                onSeekToSeconds = { sec ->
                                    viewModel.seekToPositionMs((sec * 1_000.0).roundToLong())
                                },
                                onToggleTimeMode = viewModel::toggleTimeDisplayMode,
                            )

                            TvSkipSegmentBanner(
                                itemId = nowPlaying.itemId,
                                activeSegment = state.activeSegment,
                                onSkip = { seg -> viewModel.seekToPositionMs(seg.endMs) },
                            )

                            TvTransportSection(
                                session = session,
                                skipNavMode = state.skipNavMode,
                                chapters = state.chapters,
                                displayedPositionMs = state.displayedPositionMs,
                                effectivePlaybackRate = state.effectivePlaybackRate,
                                onPreviousTrack = viewModel::previousTrack,
                                onNextTrack = viewModel::nextTrack,
                                onPreviousChapter = viewModel::previousChapter,
                                onNextChapter = viewModel::nextChapter,
                                onSeekRelative = viewModel::seekRelative,
                                onTogglePlayPause = viewModel::togglePlayPause,
                                onOpenSpeed = { activePicker = ActiveTrackPicker.SPEED },
                                onStop = viewModel::stop,
                            )

                            TvTracksRow(
                                session = session,
                                subtitleSearchAvailable = state.subtitleSearchAvailable,
                                onOpenAudio = { activePicker = ActiveTrackPicker.AUDIO },
                                onOpenSubtitles = {
                                    viewModel.closeSubtitleSearch()
                                    activePicker = ActiveTrackPicker.SUBTITLE
                                },
                            )

                            if (TvRemoteFormatters.isVolumeSupported(session)) {
                                TvVolumeCard(
                                    session = session,
                                    onVolumeDown = viewModel::volumeDown,
                                    onToggleMute = viewModel::toggleMute,
                                    onVolumeUp = viewModel::volumeUp,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // Track / Subtitle Search / Speed Picker Dialog
    val currentSession = state.session
    if (activePicker != null && currentSession != null && currentSession.isPlaying) {
        when (activePicker) {
            ActiveTrackPicker.AUDIO -> {
                val options = currentSession.audioTracks.map { track ->
                    TrackPickerOption(
                        index = track.index,
                        title = track.displayTitle.ifBlank { "Track ${track.index}" },
                        subtitle = TvRemoteFormatters.formatAudioTrackMeta(track),
                    )
                }
                TvTrackPickerDialog(
                    title = "Audio track",
                    options = options,
                    selectedIndex = currentSession.audioStreamIndex,
                    onSelect = { idx ->
                        activePicker = null
                        viewModel.setAudioStream(idx)
                    },
                    onDismiss = { activePicker = null },
                )
            }

            ActiveTrackPicker.SUBTITLE -> {
                val options = buildList {
                    add(TrackPickerOption(index = -1, title = "Off", subtitle = "Disable subtitles"))
                    currentSession.subtitleTracks.forEach { track ->
                        add(
                            TrackPickerOption(
                                index = track.index,
                                title = track.displayTitle.ifBlank { "Subtitle ${track.index}" },
                                subtitle = TvRemoteFormatters.formatSubtitleTrackMeta(track),
                            ),
                        )
                    }
                }
                val selectedSub = currentSession.subtitleStreamIndex?.takeIf { it >= 0 } ?: -1
                TvSubtitlePickerDialog(
                    options = options,
                    selectedIndex = selectedSub,
                    canSearchOnline = state.subtitleSearchAvailable &&
                        !currentSession.nowPlaying?.itemId.isNullOrBlank(),
                    searchOpen = state.subtitleSearchOpen,
                    searchLanguage = state.subtitleSearchLanguage,
                    searchLoading = state.subtitleSearchLoading,
                    searchError = state.subtitleSearchError,
                    searchResults = state.subtitleSearchResults,
                    downloadingSubtitleId = state.downloadingSubtitleId,
                    onSelectTrack = { idx ->
                        viewModel.closeSubtitleSearch()
                        activePicker = null
                        viewModel.setSubtitleStream(idx)
                    },
                    onOpenSearch = { lang -> viewModel.openSubtitleSearch(lang) },
                    onCloseSearch = { viewModel.closeSubtitleSearch() },
                    onDownloadSubtitle = { sub ->
                        viewModel.downloadRemoteSubtitle(sub) {
                            activePicker = null
                        }
                    },
                    onDismiss = {
                        viewModel.closeSubtitleSearch()
                        activePicker = null
                    },
                )
            }

            ActiveTrackPicker.SPEED -> {
                TvSpeedPickerDialog(
                    currentRate = state.effectivePlaybackRate,
                    onSelect = { rate ->
                        activePicker = null
                        viewModel.setPlaybackRate(rate)
                    },
                    onDismiss = { activePicker = null },
                )
            }

            null -> Unit
        }
    }
}

@Composable
private fun TvMediaHeroSection(
    nowPlaying: TvNowPlaying,
    posterUrl: String?,
    durationSeconds: Long,
    activeChapterTitle: String?,
    posterWidth: Dp,
    verticalLayout: Boolean,
    onOpenDetail: (() -> Unit)?,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val primaryTitle = TvRemoteFormatters.primaryTitle(nowPlaying)
    val episodeSubtitle = if (nowPlaying.isEpisode) TvRemoteFormatters.secondarySubtitle(nowPlaying) else null
    val metaLine = TvRemoteFormatters.heroMetaLine(nowPlaying, durationSeconds)

    val posterBox: @Composable () -> Unit = {
        val posterShape = RoundedCornerShape(PcDimens.RadiusMd)
        val interactionSource = remember { MutableInteractionSource() }
        Box(
            modifier = Modifier
                .width(posterWidth)
                .aspectRatio(2f / 3f)
                .clip(posterShape)
                .background(colors.surfaceRaised)
                .border(0.5.dp, colors.hairline, posterShape)
                .then(
                    if (onOpenDetail != null) {
                        Modifier
                            .pcPointerHand()
                            .clickable(
                                role = Role.Button,
                                interactionSource = interactionSource,
                                indication = ripple(),
                                onClick = onOpenDetail,
                            )
                    } else {
                        Modifier
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (nowPlaying.isEpisode) Icons.Rounded.Tv else Icons.Rounded.Movie,
                contentDescription = null,
                tint = colors.textFaint,
                modifier = Modifier.size(28.dp),
            )
            if (!posterUrl.isNullOrBlank()) {
                AsyncImage(
                    model = posterUrl,
                    contentDescription = primaryTitle,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }

    val metaColumn: @Composable (Modifier) -> Unit = { colModifier ->
        Column(
            modifier = colModifier,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = primaryTitle,
                color = colors.text,
                fontSize = 19.sp,
                lineHeight = 23.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!episodeSubtitle.isNullOrBlank()) {
                Text(
                    text = episodeSubtitle,
                    color = colors.textDim,
                    style = type.caption.tabular(),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (!metaLine.isNullOrBlank()) {
                Text(
                    text = metaLine,
                    color = colors.textFaint,
                    style = type.caption.tabular(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (!activeChapterTitle.isNullOrBlank()) {
                Text(
                    text = activeChapterTitle,
                    color = colors.textDim,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            if (onOpenDetail != null) {
                Row(
                    modifier = Modifier
                        .padding(top = 4.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .pcPointerHand()
                        .clickable(role = Role.Button, onClick = onOpenDetail)
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "View details",
                        color = colors.accent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Icon(
                        imageVector = Icons.Rounded.ChevronRight,
                        contentDescription = null,
                        tint = colors.accent,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }
    }

    if (verticalLayout) {
        PcCard(contentPadding = PaddingValues(16.dp)) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                posterBox()
                metaColumn(Modifier.fillMaxWidth())
            }
        }
    } else {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            posterBox()
            metaColumn(Modifier.weight(1f))
        }
    }
}

@Composable
private fun TvScrubberSection(
    displayedPositionSeconds: Double,
    durationSeconds: Double,
    canSeek: Boolean,
    showRemainingTime: Boolean,
    endsAtText: String?,
    chapters: List<WatchChapter>,
    trickplay: WatchTrickplayInfo?,
    tileCache: TrickplayTileCache,
    onScrubChange: (Float) -> Unit,
    onScrubCommit: () -> Unit,
    onSeekToSeconds: (Double) -> Unit,
    onToggleTimeMode: () -> Unit,
) {
    val colors = LocalPcColors.current
    val durationSec = durationSeconds.roundToLong().coerceAtLeast(0L)
    val durationMs = (durationSeconds * 1_000.0).roundToLong().coerceAtLeast(0L)
    val displayedSec = displayedPositionSeconds.roundToLong().coerceIn(0L, durationSec)
    val displayedMs = (displayedPositionSeconds * 1_000.0).roundToLong().coerceIn(0L, durationMs)

    var dragging by remember { mutableStateOf(false) }
    var dragPositionMs by remember { mutableLongStateOf(displayedMs) }
    var hoverPositionMs by remember { mutableStateOf<Long?>(null) }
    var barWidthPx by remember { mutableFloatStateOf(1f) }

    val previewPositionMs: Long? = when {
        dragging -> dragPositionMs
        hoverPositionMs != null -> hoverPositionMs
        else -> null
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (previewPositionMs != null && durationMs > 0L) {
            TvScrubPreviewPopup(
                positionMs = previewPositionMs,
                durationMs = durationMs,
                trickplay = trickplay,
                chapters = chapters,
                tileCache = tileCache,
                barWidthPx = barWidthPx,
            )
        }

        TvScrubberBar(
            positionMs = if (dragging) dragPositionMs else displayedMs,
            durationMs = durationMs,
            enabled = canSeek && durationMs > 0L,
            chapters = chapters,
            dragging = dragging,
            hoverPositionMs = hoverPositionMs,
            onBarWidthChanged = { barWidthPx = it },
            onHoverPositionChange = { hoverPositionMs = it },
            onScrubStart = { posMs ->
                dragging = true
                dragPositionMs = posMs
                onScrubChange(posMs / 1_000f)
            },
            onScrubMove = { posMs ->
                dragPositionMs = posMs
                onScrubChange(posMs / 1_000f)
            },
            onScrubEnd = { posMs ->
                dragging = false
                dragPositionMs = posMs
                onScrubChange(posMs / 1_000f)
                onScrubCommit()
            },
            onTapSeek = { posMs ->
                onSeekToSeconds(posMs / 1_000.0)
            },
            modifier = Modifier.fillMaxWidth(),
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = TvRemoteFormatters.formatDuration(displayedSec),
                color = colors.textDim,
                style = TabularNumStyle.copy(
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                ),
            )
            if (!endsAtText.isNullOrBlank()) {
                Text(
                    text = endsAtText,
                    color = colors.textFaint,
                    style = TabularNumStyle.copy(
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = if (showRemainingTime) {
                    TvRemoteFormatters.formatRemaining(displayedSec, durationSec)
                } else {
                    TvRemoteFormatters.formatDuration(durationSec)
                },
                color = colors.textDim,
                style = TabularNumStyle.copy(
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                ),
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .pcPointerHand()
                    .clickable(onClick = onToggleTimeMode)
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            )
        }
    }
}

@Composable
private fun TvScrubberBar(
    positionMs: Long,
    durationMs: Long,
    enabled: Boolean,
    chapters: List<WatchChapter>,
    dragging: Boolean,
    hoverPositionMs: Long?,
    onBarWidthChanged: (Float) -> Unit,
    onHoverPositionChange: (Long?) -> Unit,
    onScrubStart: (Long) -> Unit,
    onScrubMove: (Long) -> Unit,
    onScrubEnd: (Long) -> Unit,
    onTapSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    var barWidthPx by remember { mutableFloatStateOf(1f) }
    var activeDragPosMs by remember { mutableLongStateOf(positionMs) }

    val playedFrac = if (durationMs > 0L) {
        (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }
    val hoverFrac = if (hoverPositionMs != null && durationMs > 0L) {
        (hoverPositionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
    } else {
        null
    }

    Box(
        modifier = modifier
            .height(36.dp)
            .pcPointerHand(enabled = enabled)
            .onSizeChanged { size ->
                val w = size.width.toFloat().coerceAtLeast(1f)
                barWidthPx = w
                onBarWidthChanged(w)
            }
            .pointerInput(durationMs, enabled) {
                if (!enabled || durationMs <= 0L) return@pointerInput
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        val first = event.changes.firstOrNull() ?: continue
                        if (first.type != PointerType.Mouse) continue
                        when (event.type) {
                            PointerEventType.Enter,
                            PointerEventType.Move,
                            -> {
                                onHoverPositionChange(
                                    WatchPlayerHelpers.computeHoverScrubPositionMs(
                                        pointerX = first.position.x,
                                        barWidthPx = barWidthPx,
                                        durationMs = durationMs,
                                    ),
                                )
                            }
                            PointerEventType.Exit -> onHoverPositionChange(null)
                        }
                    }
                }
            }
            .pointerInput(durationMs, enabled) {
                if (!enabled || durationMs <= 0L) return@pointerInput
                detectTapGestures { offset ->
                    val frac = (offset.x / barWidthPx).coerceIn(0f, 1f)
                    onTapSeek((frac * durationMs).toLong())
                }
            }
            .pointerInput(durationMs, enabled) {
                if (!enabled || durationMs <= 0L) return@pointerInput
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        val frac = (offset.x / barWidthPx).coerceIn(0f, 1f)
                        activeDragPosMs = (frac * durationMs).toLong()
                        onScrubStart(activeDragPosMs)
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        val frac = (change.position.x / barWidthPx).coerceIn(0f, 1f)
                        activeDragPosMs = (frac * durationMs).toLong()
                        onScrubMove(activeDragPosMs)
                    },
                    onDragEnd = {
                        onScrubEnd(activeDragPosMs)
                    },
                    onDragCancel = {
                        onScrubEnd(activeDragPosMs)
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(24.dp),
        ) {
            val activeAccent = if (enabled) colors.accent else colors.textFaint
            val trackH = if (dragging || hoverFrac != null) 5.5.dp.toPx() else 4.dp.toPx()
            val cy = size.height / 2f
            val top = cy - trackH / 2f
            val corner = CornerRadius(trackH / 2f, trackH / 2f)
            val thumbRadius = if (dragging || hoverFrac != null) 8.dp.toPx() else 6.5.dp.toPx()
            val trackStartX = thumbRadius
            val trackEndX = (size.width - thumbRadius).coerceAtLeast(trackStartX)
            val usableW = (trackEndX - trackStartX).coerceAtLeast(1f)

            // Continuous inactive track (no gaps or split segments)
            drawRoundRect(
                color = colors.meterTrack,
                topLeft = Offset(trackStartX, top),
                size = Size(usableW, trackH),
                cornerRadius = corner,
            )

            // Hover highlight on desktop/DeX
            if (hoverFrac != null && hoverFrac > playedFrac) {
                drawRoundRect(
                    color = colors.text.copy(alpha = 0.22f),
                    topLeft = Offset(trackStartX + usableW * playedFrac, top),
                    size = Size(usableW * (hoverFrac - playedFrac), trackH),
                    cornerRadius = corner,
                )
            }

            // Continuous active played track
            if (playedFrac > 0f) {
                drawRoundRect(
                    color = activeAccent,
                    topLeft = Offset(trackStartX, top),
                    size = Size(usableW * playedFrac, trackH),
                    cornerRadius = corner,
                )
            }

            // Subtle chapter tick markers when 2+ chapters exist
            if (durationMs > 0L && chapters.size >= 2) {
                val tickW = 1.5.dp.toPx()
                val tickH = trackH + 3.dp.toPx()
                val tickTop = cy - tickH / 2f
                chapters.forEach { ch ->
                    val chMs = WatchPlayerHelpers.ticksToMs(ch.startPositionTicks)
                    val cf = (chMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
                    if (cf > 0.01f && cf < 0.99f) {
                        val x = trackStartX + usableW * cf
                        drawRoundRect(
                            color = if (cf <= playedFrac) {
                                colors.onAccent.copy(alpha = 0.65f)
                            } else {
                                colors.textDim.copy(alpha = 0.65f)
                            },
                            topLeft = Offset(x - tickW / 2f, tickTop),
                            size = Size(tickW, tickH),
                            cornerRadius = CornerRadius(tickW / 2f, tickW / 2f),
                        )
                    }
                }
            }

            // Round thumb seamlessly centered on the track
            drawCircle(
                color = activeAccent,
                radius = thumbRadius,
                center = Offset(trackStartX + usableW * playedFrac, cy),
            )
        }
    }
}

@Composable
private fun TvScrubPreviewPopup(
    positionMs: Long,
    durationMs: Long,
    trickplay: WatchTrickplayInfo?,
    chapters: List<WatchChapter>,
    tileCache: TrickplayTileCache,
    barWidthPx: Float,
) {
    val colors = LocalPcColors.current
    val density = LocalDensity.current

    val frame = remember(trickplay, positionMs) {
        trickplay?.let { WatchPlayerHelpers.trickplayFrameForPosition(it, positionMs) }
    }
    val chapterTitle = remember(chapters, positionMs) {
        WatchPlayerHelpers.activeChapterTitle(chapters, positionMs)
    }

    var tileBitmap by remember(tileCache, frame?.tileIndex) {
        mutableStateOf<Bitmap?>(frame?.let { tileCache.getCached(it.tileIndex) })
    }
    LaunchedEffect(tileCache, frame?.tileIndex, frame?.tileUrl) {
        val f = frame ?: run {
            tileBitmap = null
            return@LaunchedEffect
        }
        val cached = tileCache.getCached(f.tileIndex)
        tileBitmap = cached ?: tileCache.loadTile(f.tileIndex, f.tileUrl)
    }

    val hasThumb = trickplay != null && frame != null
    val thumbWidthDp = 156.dp
    val thumbHeightDp = if (trickplay != null && trickplay.width > 0 && trickplay.height > 0) {
        (156f * (trickplay.height.toFloat() / trickplay.width.toFloat())).coerceIn(72f, 108f).dp
    } else {
        88.dp
    }

    var popupWidthPx by remember { mutableIntStateOf(0) }
    val fallbackCardWidthPx = with(density) { (if (hasThumb) 164.dp else 88.dp).toPx() }
    val cardWidthPx = if (popupWidthPx > 0) popupWidthPx.toFloat() else fallbackCardWidthPx
    val scrubFrac = if (durationMs > 0L) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f
    val thumbCenterX = barWidthPx * scrubFrac
    val maxLeftPx = (barWidthPx - cardWidthPx).coerceAtLeast(0f)
    val clampedLeftPx = (thumbCenterX - cardWidthPx / 2f).coerceIn(0f, maxLeftPx)

    Box(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .offset { IntOffset(clampedLeftPx.roundToInt(), 0) }
                .onSizeChanged { popupWidthPx = it.width }
                .widthIn(max = if (hasThumb) 168.dp else 184.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(colors.surface)
                .border(0.5.dp, colors.hairline, RoundedCornerShape(10.dp))
                .padding(if (hasThumb) 4.dp else 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (hasThumb && trickplay != null && frame != null) {
                Box(
                    modifier = Modifier
                        .width(thumbWidthDp)
                        .height(thumbHeightDp)
                        .clip(RoundedCornerShape(7.dp))
                        .background(colors.media),
                    contentAlignment = Alignment.Center,
                ) {
                    val bmp = tileBitmap
                    if (bmp != null && !bmp.isRecycled) {
                        val imgBitmap = remember(bmp) { bmp.asImageBitmap() }
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            val srcX = (frame.col * trickplay.width).coerceIn(0, (imgBitmap.width - 1).coerceAtLeast(0))
                            val srcY = (frame.row * trickplay.height).coerceIn(0, (imgBitmap.height - 1).coerceAtLeast(0))
                            val srcW = trickplay.width.coerceAtMost((imgBitmap.width - srcX).coerceAtLeast(1))
                            val srcH = trickplay.height.coerceAtMost((imgBitmap.height - srcY).coerceAtLeast(1))
                            drawImage(
                                image = imgBitmap,
                                srcOffset = IntOffset(srcX, srcY),
                                srcSize = IntSize(srcW, srcH),
                                dstOffset = IntOffset.Zero,
                                dstSize = IntSize(
                                    size.width.roundToInt().coerceAtLeast(1),
                                    size.height.roundToInt().coerceAtLeast(1),
                                ),
                            )
                        }
                    } else {
                        CircularProgressIndicator(
                            color = colors.accent,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }

            Text(
                text = TvRemoteFormatters.formatDuration((positionMs / 1_000L).coerceAtLeast(0L)),
                color = colors.text,
                style = TabularNumStyle.copy(
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                maxLines = 1,
            )

            if (!chapterTitle.isNullOrBlank()) {
                Text(
                    text = chapterTitle,
                    color = colors.textDim,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun TvSkipSegmentBanner(
    itemId: String,
    activeSegment: WatchMediaSegment?,
    onSkip: (WatchMediaSegment) -> Unit,
) {
    val colors = LocalPcColors.current
    var lastActiveSeg by remember(itemId) { mutableStateOf<WatchMediaSegment?>(null) }
    if (activeSegment != null) {
        lastActiveSeg = activeSegment
    }

    AnimatedVisibility(
        visible = activeSegment != null,
        enter = fadeIn() + expandVertically(),
        exit = fadeOut() + shrinkVertically(),
        modifier = Modifier.fillMaxWidth(),
    ) {
        val seg = activeSegment ?: lastActiveSeg
        if (seg != null) {
            val shape = RoundedCornerShape(PcDimens.RadiusMd)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .clip(shape)
                    .background(colors.accentSoft)
                    .border(1.dp, colors.accent, shape)
                    .pcPointerHand()
                    .clickable(role = Role.Button) { onSkip(seg) }
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            ) {
                Icon(
                    imageVector = Icons.Rounded.FastForward,
                    contentDescription = null,
                    tint = colors.accent,
                    modifier = Modifier.size(19.dp),
                )
                Text(
                    text = WatchPlayerHelpers.segmentButtonLabel(seg.type),
                    color = colors.text,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun TvTransportSection(
    session: TvSessionResponse,
    skipNavMode: TvSkipNavMode,
    chapters: List<WatchChapter>,
    displayedPositionMs: Long,
    effectivePlaybackRate: Float,
    onPreviousTrack: () -> Unit,
    onNextTrack: () -> Unit,
    onPreviousChapter: () -> Unit,
    onNextChapter: () -> Unit,
    onSeekRelative: (Double) -> Unit,
    onTogglePlayPause: () -> Unit,
    onOpenSpeed: () -> Unit,
    onStop: () -> Unit,
) {
    val colors = LocalPcColors.current
    val prevChapterTarget = remember(chapters, displayedPositionMs, skipNavMode) {
        if (skipNavMode == TvSkipNavMode.CHAPTER) {
            TvRemoteFormatters.previousChapterTargetMs(chapters, displayedPositionMs)
        } else {
            null
        }
    }
    val nextChapterTarget = remember(chapters, displayedPositionMs, skipNavMode) {
        if (skipNavMode == TvSkipNavMode.CHAPTER) {
            TvRemoteFormatters.nextChapterTargetMs(chapters, displayedPositionMs)
        } else {
            null
        }
    }
    val showSpeed = TvRemoteFormatters.isPlaybackRateSupported(session)

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = if (skipNavMode == TvSkipNavMode.NONE) {
                Arrangement.spacedBy(24.dp, Alignment.CenterHorizontally)
            } else {
                Arrangement.SpaceEvenly
            },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (skipNavMode != TvSkipNavMode.NONE) {
                val isChapter = skipNavMode == TvSkipNavMode.CHAPTER
                PcIconButton(
                    icon = Icons.Rounded.SkipPrevious,
                    contentDescription = if (isChapter) "Previous chapter" else "Previous episode",
                    onClick = if (isChapter) onPreviousChapter else onPreviousTrack,
                    enabled = if (isChapter) session.canSeek && prevChapterTarget != null else true,
                    tint = colors.text,
                    iconSize = 26.dp,
                    visualSize = 44.dp,
                )
            }

            PcIconButton(
                icon = Icons.Rounded.Replay10,
                contentDescription = "Rewind 10 seconds",
                onClick = { onSeekRelative(-10.0) },
                enabled = session.canSeek,
                tint = colors.text,
                iconSize = 28.dp,
                visualSize = 44.dp,
            )

            PlayPausePrimaryButton(
                isPaused = session.isPaused,
                onClick = onTogglePlayPause,
            )

            PcIconButton(
                icon = Icons.Rounded.Forward30,
                contentDescription = "Forward 30 seconds",
                onClick = { onSeekRelative(30.0) },
                enabled = session.canSeek,
                tint = colors.text,
                iconSize = 28.dp,
                visualSize = 44.dp,
            )

            if (skipNavMode != TvSkipNavMode.NONE) {
                val isChapter = skipNavMode == TvSkipNavMode.CHAPTER
                PcIconButton(
                    icon = Icons.Rounded.SkipNext,
                    contentDescription = if (isChapter) "Next chapter" else "Next episode",
                    onClick = if (isChapter) onNextChapter else onNextTrack,
                    enabled = if (isChapter) session.canSeek && nextChapterTarget != null else true,
                    tint = colors.text,
                    iconSize = 26.dp,
                    visualSize = 44.dp,
                )
            }
        }

        // Secondary action row: optional Speed pill (only if supported) + lighter destructive Stop pill
        Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showSpeed) {
                TvSpeedPillButton(
                    rate = effectivePlaybackRate,
                    onClick = onOpenSpeed,
                )
            }
            TvStopPlaybackButton(onClick = onStop)
        }
    }
}

@Composable
private fun TvSpeedPillButton(
    rate: Float,
    onClick: () -> Unit,
) {
    val colors = LocalPcColors.current
    val shape = RoundedCornerShape(PcDimens.RadiusPill)
    val isCustom = kotlin.math.abs(rate - 1.0f) >= 0.01f
    val interactionSource = remember { MutableInteractionSource() }

    Box(
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .pcPointerHand()
            .clickable(
                role = Role.Button,
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .height(36.dp)
                .clip(shape)
                .background(if (isCustom) colors.accentSoft else colors.surface)
                .border(
                    width = 1.dp,
                    color = if (isCustom) colors.accent.copy(alpha = 0.55f) else colors.hairline,
                    shape = shape,
                )
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Speed,
                contentDescription = "Playback speed",
                tint = if (isCustom) colors.accent else colors.textDim,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = WatchPlayerHelpers.formatSpeed(rate),
                color = if (isCustom) colors.accent else colors.text,
                style = TabularNumStyle.copy(
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                ),
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun TvStopPlaybackButton(
    onClick: () -> Unit,
) {
    val colors = LocalPcColors.current
    val shape = RoundedCornerShape(PcDimens.RadiusPill)
    val interactionSource = remember { MutableInteractionSource() }

    Box(
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .pcPointerHand()
            .clickable(
                role = Role.Button,
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .height(36.dp)
                .clip(shape)
                .background(colors.surface)
                .border(1.dp, colors.bad.copy(alpha = 0.45f), shape)
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Stop,
                contentDescription = null,
                tint = colors.bad,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = "Stop playback",
                color = colors.bad,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun PlayPausePrimaryButton(
    isPaused: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalPcColors.current
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .size(64.dp)
            .clip(CircleShape)
            .background(colors.accent)
            .pcPointerHand()
            .clickable(
                role = Role.Button,
                interactionSource = interactionSource,
                indication = ripple(),
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = if (isPaused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
            contentDescription = if (isPaused) "Play" else "Pause",
            tint = colors.onAccent,
            modifier = Modifier.size(32.dp),
        )
    }
}

@Composable
private fun TvTracksRow(
    session: TvSessionResponse,
    subtitleSearchAvailable: Boolean,
    onOpenAudio: () -> Unit,
    onOpenSubtitles: () -> Unit,
) {
    val colors = LocalPcColors.current
    val audioEnabled = session.audioTracks.isNotEmpty() &&
        TvRemoteFormatters.supportsCommand(session, "SetAudioStreamIndex")
    val subtitlesEnabled = TvRemoteFormatters.supportsCommand(session, "SetSubtitleStreamIndex") &&
        (session.subtitleTracks.isNotEmpty() || subtitleSearchAvailable)
    val subtitleActive = (session.subtitleStreamIndex ?: -1) >= 0

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        TvTrackSummaryCard(
            label = "Audio",
            value = TvRemoteFormatters.activeAudioLabel(session),
            icon = Icons.Rounded.Audiotrack,
            valueColor = colors.text,
            enabled = audioEnabled,
            onClick = onOpenAudio,
            modifier = Modifier.weight(1f),
        )
        TvTrackSummaryCard(
            label = "Subtitles",
            value = TvRemoteFormatters.activeSubtitleLabel(session),
            icon = if (subtitleActive) Icons.Rounded.Subtitles else Icons.Rounded.SubtitlesOff,
            valueColor = if (subtitleActive) colors.accent else colors.textDim,
            enabled = subtitlesEnabled,
            onClick = onOpenSubtitles,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun TvTrackSummaryCard(
    label: String,
    value: String,
    icon: ImageVector,
    valueColor: Color,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tabularValue: Boolean = false,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    PcCard(
        modifier = modifier.alpha(if (enabled) 1f else 0.5f),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 11.dp),
        onClick = if (enabled) onClick else null,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = colors.textDim,
                modifier = Modifier.size(18.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = label,
                    color = colors.textFaint,
                    style = type.micro,
                    maxLines = 1,
                )
                Text(
                    text = value,
                    color = valueColor,
                    style = if (tabularValue) {
                        type.cardTitle.copy(fontSize = 13.5.sp).tabular()
                    } else {
                        type.cardTitle.copy(fontSize = 13.5.sp)
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun TvVolumeCard(
    session: TvSessionResponse,
    onVolumeDown: () -> Unit,
    onToggleMute: () -> Unit,
    onVolumeUp: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val volDownEnabled = TvRemoteFormatters.supportsCommand(session, "VolumeDown")
    val muteEnabled = TvRemoteFormatters.supportsCommand(session, "ToggleMute")
    val volUpEnabled = TvRemoteFormatters.supportsCommand(session, "VolumeUp")
    val reportedLevel = session.volumeLevel

    PcCard(
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Volume",
                    color = colors.text,
                    style = type.cardTitle,
                )
                when {
                    session.isMuted -> {
                        Text(
                            text = "Muted",
                            color = colors.warn,
                            style = type.caption.copy(fontWeight = FontWeight.Medium),
                        )
                    }
                    reportedLevel != null -> {
                        Text(
                            text = "$reportedLevel%",
                            color = colors.textDim,
                            style = TabularNumStyle.copy(
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                            ),
                        )
                    }
                }
            }

            if (reportedLevel != null) {
                val frac = (reportedLevel / 100f).coerceIn(0f, 1f)
                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp),
                ) {
                    val corner = CornerRadius(size.height / 2f, size.height / 2f)
                    drawRoundRect(
                        color = colors.meterTrack,
                        topLeft = Offset.Zero,
                        size = size,
                        cornerRadius = corner,
                    )
                    if (frac > 0f) {
                        drawRoundRect(
                            color = if (session.isMuted) colors.textFaint else colors.accent,
                            topLeft = Offset.Zero,
                            size = Size(size.width * frac, size.height),
                            cornerRadius = corner,
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TvVolumeStepButton(
                    icon = Icons.Rounded.Remove,
                    label = "Down",
                    contentDescription = "Volume down",
                    enabled = volDownEnabled,
                    onClick = onVolumeDown,
                    modifier = Modifier.weight(1f),
                )
                TvVolumeStepButton(
                    icon = if (session.isMuted) {
                        Icons.AutoMirrored.Rounded.VolumeOff
                    } else {
                        Icons.AutoMirrored.Rounded.VolumeUp
                    },
                    label = if (session.isMuted) "Muted" else "Mute",
                    contentDescription = if (session.isMuted) "Unmute" else "Mute",
                    enabled = muteEnabled,
                    highlighted = session.isMuted,
                    highlightBg = colors.warnSoft,
                    highlightFg = colors.warn,
                    onClick = onToggleMute,
                    modifier = Modifier.weight(1f),
                )
                TvVolumeStepButton(
                    icon = Icons.Rounded.Add,
                    label = "Up",
                    contentDescription = "Volume up",
                    enabled = volUpEnabled,
                    onClick = onVolumeUp,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun TvVolumeStepButton(
    icon: ImageVector,
    label: String,
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
    highlightBg: Color = Color.Transparent,
    highlightFg: Color = Color.Unspecified,
) {
    val colors = LocalPcColors.current
    val shape = RoundedCornerShape(PcDimens.RadiusMd)
    val bg = when {
        !enabled -> colors.surfaceRaised.copy(alpha = 0.5f)
        highlighted -> highlightBg
        else -> colors.surfaceRaised
    }
    val fg = when {
        !enabled -> colors.textFaint
        highlighted && highlightFg != Color.Unspecified -> highlightFg
        else -> colors.text
    }
    val interactionSource = remember { MutableInteractionSource() }

    Row(
        modifier = modifier
            .height(44.dp)
            .clip(shape)
            .background(bg)
            .pcPointerHand(enabled = enabled)
            .clickable(
                enabled = enabled,
                role = Role.Button,
                interactionSource = interactionSource,
                indication = ripple(),
                onClick = onClick,
            )
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = fg,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = label,
            color = fg,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}

@Composable
private fun TvTrackPickerDialog(
    title: String,
    options: List<TrackPickerOption>,
    selectedIndex: Int?,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = true),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(PcDimens.RadiusLg))
                .background(colors.surface)
                .border(0.5.dp, colors.hairline, RoundedCornerShape(PcDimens.RadiusLg))
                .padding(top = 18.dp, bottom = 12.dp),
        ) {
            Text(
                text = title,
                color = colors.text,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 20.dp),
            )
            Spacer(modifier = Modifier.height(10.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                options.forEachIndexed { idx, option ->
                    val selected = option.index == selectedIndex
                    val interactionSource = remember { MutableInteractionSource() }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 52.dp)
                            .pcPointerHand()
                            .clickable(
                                role = Role.RadioButton,
                                interactionSource = interactionSource,
                                indication = ripple(),
                                onClick = { onSelect(option.index) },
                            )
                            .padding(horizontal = 20.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            imageVector = if (selected) {
                                Icons.Rounded.RadioButtonChecked
                            } else {
                                Icons.Rounded.RadioButtonUnchecked
                            },
                            contentDescription = null,
                            tint = if (selected) colors.accent else colors.textFaint,
                            modifier = Modifier.size(20.dp),
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = option.title,
                                color = if (selected) colors.text else colors.textDim,
                                style = type.cardTitle.copy(
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                ),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (!option.subtitle.isNullOrBlank()) {
                                Text(
                                    text = option.subtitle,
                                    color = colors.textFaint,
                                    style = type.caption,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    if (idx < options.lastIndex) {
                        HorizontalDivider(
                            modifier = Modifier.padding(start = 52.dp),
                            thickness = 0.5.dp,
                            color = colors.hairline,
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
            ) {
                PcButton(
                    label = "Close",
                    onClick = onDismiss,
                    variant = PcButtonVariant.Subtle,
                    compact = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun TvSubtitlePickerDialog(
    options: List<TrackPickerOption>,
    selectedIndex: Int,
    canSearchOnline: Boolean,
    searchOpen: Boolean,
    searchLanguage: String,
    searchLoading: Boolean,
    searchError: String?,
    searchResults: List<WatchRemoteSubtitle>,
    downloadingSubtitleId: String?,
    onSelectTrack: (Int) -> Unit,
    onOpenSearch: (String) -> Unit,
    onCloseSearch: () -> Unit,
    onDownloadSubtitle: (WatchRemoteSubtitle) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = true),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(PcDimens.RadiusLg))
                .background(colors.surface)
                .border(0.5.dp, colors.hairline, RoundedCornerShape(PcDimens.RadiusLg))
                .padding(top = 16.dp, bottom = 12.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = if (searchOpen) 12.dp else 20.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (searchOpen) {
                    PcIconButton(
                        icon = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Back to subtitles",
                        onClick = onCloseSearch,
                        tint = colors.text,
                        iconSize = 20.dp,
                        visualSize = 36.dp,
                    )
                }
                Text(
                    text = if (searchOpen) "Search & download subtitles" else "Subtitles",
                    color = colors.text,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            if (searchOpen) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(WatchPlayerHelpers.SUBTITLE_LANGUAGES, key = { it.first }) { (code, label) ->
                            val selected = searchLanguage.equals(code, ignoreCase = true)
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(PcDimens.RadiusPill))
                                    .background(if (selected) colors.accentSoft else colors.surfaceRaised)
                                    .pcPointerHand(enabled = !searchLoading)
                                    .clickable(enabled = !searchLoading) {
                                        onOpenSearch(code)
                                    }
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                            ) {
                                Text(
                                    text = label,
                                    color = if (selected) colors.accent else colors.textDim,
                                    fontSize = 12.5.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                )
                            }
                        }
                    }

                    if (!searchError.isNullOrBlank()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(PcDimens.RadiusMd))
                                .background(colors.badSoft)
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = searchError,
                                color = colors.bad,
                                fontSize = 12.5.sp,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = "Retry",
                                color = colors.text,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .pcPointerHand()
                                    .clickable { onOpenSearch(searchLanguage) }
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }

                    when {
                        searchLoading -> {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(220.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                CircularProgressIndicator(
                                    color = colors.accent,
                                    strokeWidth = 2.5.dp,
                                    modifier = Modifier.size(26.dp),
                                )
                            }
                        }

                        searchResults.isEmpty() -> {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(180.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = if (!searchError.isNullOrBlank()) {
                                        "Couldn't load online subtitles"
                                    } else {
                                        "No online subtitles found for this language"
                                    },
                                    color = colors.textDim,
                                    fontSize = 13.sp,
                                )
                            }
                        }

                        else -> {
                            LazyColumn(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 320.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                items(searchResults, key = { it.id }) { sub ->
                                    val downloading = downloadingSubtitleId == sub.id
                                    val meta = WatchPlayerHelpers.formatSubtitleMeta(sub)
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(colors.surfaceRaised)
                                            .pcPointerHand(enabled = downloadingSubtitleId == null)
                                            .clickable(enabled = downloadingSubtitleId == null) {
                                                onDownloadSubtitle(sub)
                                            }
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        Column(
                                            modifier = Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(3.dp),
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            ) {
                                                if (sub.isHashMatch) {
                                                    Box(
                                                        modifier = Modifier
                                                            .clip(RoundedCornerShape(PcDimens.RadiusPill))
                                                            .background(colors.accentSoft)
                                                            .padding(horizontal = 7.dp, vertical = 2.dp),
                                                    ) {
                                                        Text(
                                                            text = "Exact match",
                                                            color = colors.accent,
                                                            fontSize = 10.5.sp,
                                                            fontWeight = FontWeight.Medium,
                                                        )
                                                    }
                                                }
                                                Text(
                                                    text = sub.name.ifBlank { "Subtitle" },
                                                    color = colors.text,
                                                    fontSize = 13.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    maxLines = 2,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                            if (meta.isNotEmpty()) {
                                                Text(
                                                    text = meta,
                                                    color = colors.textDim,
                                                    style = TabularNumStyle.copy(fontSize = 11.5.sp),
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }
                                        if (downloading) {
                                            CircularProgressIndicator(
                                                color = colors.accent,
                                                strokeWidth = 2.dp,
                                                modifier = Modifier.size(18.dp),
                                            )
                                        } else {
                                            Icon(
                                                imageVector = Icons.Rounded.Download,
                                                contentDescription = "Download subtitle",
                                                tint = if (sub.isHashMatch) colors.accent else colors.textDim,
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    options.forEachIndexed { idx, option ->
                        val selected = option.index == selectedIndex
                        val interactionSource = remember { MutableInteractionSource() }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 52.dp)
                                .pcPointerHand()
                                .clickable(
                                    role = Role.RadioButton,
                                    interactionSource = interactionSource,
                                    indication = ripple(),
                                    onClick = { onSelectTrack(option.index) },
                                )
                                .padding(horizontal = 20.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Icon(
                                imageVector = if (selected) {
                                    Icons.Rounded.RadioButtonChecked
                                } else {
                                    Icons.Rounded.RadioButtonUnchecked
                                },
                                contentDescription = null,
                                tint = if (selected) colors.accent else colors.textFaint,
                                modifier = Modifier.size(20.dp),
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = option.title,
                                    color = if (selected) colors.text else colors.textDim,
                                    style = type.cardTitle.copy(
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    ),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (!option.subtitle.isNullOrBlank()) {
                                    Text(
                                        text = option.subtitle,
                                        color = colors.textFaint,
                                        style = type.caption,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                        if (idx < options.lastIndex) {
                            HorizontalDivider(
                                modifier = Modifier.padding(start = 52.dp),
                                thickness = 0.5.dp,
                                color = colors.hairline,
                            )
                        }
                    }
                }

                if (canSearchOnline) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp),
                    ) {
                        PcButton(
                            label = "Search & download subtitles",
                            onClick = { onOpenSearch(searchLanguage) },
                            variant = PcButtonVariant.Subtle,
                            icon = Icons.Rounded.Search,
                            compact = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
            ) {
                PcButton(
                    label = "Close",
                    onClick = onDismiss,
                    variant = PcButtonVariant.Subtle,
                    compact = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun TvSpeedPickerDialog(
    currentRate: Float,
    onSelect: (Float) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = true),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(PcDimens.RadiusLg))
                .background(colors.surface)
                .border(0.5.dp, colors.hairline, RoundedCornerShape(PcDimens.RadiusLg))
                .padding(top = 18.dp, bottom = 12.dp),
        ) {
            Text(
                text = "Playback speed",
                color = colors.text,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 20.dp),
            )
            Spacer(modifier = Modifier.height(10.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                TvRemoteFormatters.SPEED_OPTIONS.forEachIndexed { idx, rate ->
                    val selected = kotlin.math.abs(rate - currentRate) < 0.01f
                    val interactionSource = remember { MutableInteractionSource() }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 50.dp)
                            .pcPointerHand()
                            .clickable(
                                role = Role.RadioButton,
                                interactionSource = interactionSource,
                                indication = ripple(),
                                onClick = { onSelect(rate) },
                            )
                            .padding(horizontal = 20.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            imageVector = if (selected) {
                                Icons.Rounded.RadioButtonChecked
                            } else {
                                Icons.Rounded.RadioButtonUnchecked
                            },
                            contentDescription = null,
                            tint = if (selected) colors.accent else colors.textFaint,
                            modifier = Modifier.size(20.dp),
                        )
                        Text(
                            text = if (rate == 1.0f) "1x (Normal)" else WatchPlayerHelpers.formatSpeed(rate),
                            color = if (selected) colors.text else colors.textDim,
                            style = type.cardTitle.copy(
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            ).tabular(),
                        )
                    }
                    if (idx < TvRemoteFormatters.SPEED_OPTIONS.lastIndex) {
                        HorizontalDivider(
                            modifier = Modifier.padding(start = 52.dp),
                            thickness = 0.5.dp,
                            color = colors.hairline,
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
            ) {
                PcButton(
                    label = "Close",
                    onClick = onDismiss,
                    variant = PcButtonVariant.Subtle,
                    compact = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}
