package com.neekhar.pccontrol.feature.seerr

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CollectionsBookmark
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.OfflinePin
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.SingletonImageLoader
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.PcDimens
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.AdaptiveLayoutMetrics
import com.neekhar.pccontrol.core.ui.LocalPcWindowInfo
import com.neekhar.pccontrol.core.ui.PcAnimatedVisibility
import com.neekhar.pccontrol.core.ui.PcButton
import com.neekhar.pccontrol.core.ui.PcButtonVariant
import com.neekhar.pccontrol.core.ui.PcCard
import com.neekhar.pccontrol.core.ui.PcConfirmDialog
import com.neekhar.pccontrol.core.ui.PcContextDropdownMenu
import com.neekhar.pccontrol.core.ui.PcContextMenuItem
import com.neekhar.pccontrol.core.ui.PcDesktopHorizontalCarousel
import com.neekhar.pccontrol.core.ui.PcDesktopTwoColumnRow
import com.neekhar.pccontrol.core.ui.PcEmptyState
import com.neekhar.pccontrol.core.ui.PcErrorBanner
import com.neekhar.pccontrol.core.ui.PcIconButton
import com.neekhar.pccontrol.core.ui.PcMotion
import com.neekhar.pccontrol.core.ui.PcProgressBar
import com.neekhar.pccontrol.core.ui.PcScaffold
import com.neekhar.pccontrol.core.ui.PcSectionLabel
import com.neekhar.pccontrol.core.ui.PcSwitch
import com.neekhar.pccontrol.core.ui.PcTone
import com.neekhar.pccontrol.core.ui.RollingNumberText
import com.neekhar.pccontrol.core.ui.onSecondaryClick
import com.neekhar.pccontrol.core.ui.pcHorizontalWheelScroll
import com.neekhar.pccontrol.core.ui.pcHoverHighlight
import com.neekhar.pccontrol.core.ui.pcPointerHand
import com.neekhar.pccontrol.core.ui.pcPressScale
import com.neekhar.pccontrol.core.ui.pcTextCursor
import com.neekhar.pccontrol.core.ui.rememberReducedMotion
import com.neekhar.pccontrol.feature.tvremote.TvNowPlayingBar
import com.neekhar.pccontrol.feature.tvremote.TvRemoteUiState
import com.neekhar.pccontrol.feature.tvremote.TvRemoteViewModel
import com.neekhar.pccontrol.feature.tvremote.rememberSmartCastController
import com.neekhar.pccontrol.feature.watch.downloads.OfflineDownloadStatus
import com.neekhar.pccontrol.feature.watch.downloads.OfflineWatchItem
import com.neekhar.pccontrol.feature.watch.downloads.WatchDownloadProfile
import com.neekhar.pccontrol.feature.watch.downloads.WatchOfflineHelpers
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayHelpers
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayOpenGroup
import com.neekhar.pccontrol.feature.watch.voice.ActiveSyncPlayRoomCard
import com.neekhar.pccontrol.feature.watch.voice.VoiceCallUiState
import com.neekhar.pccontrol.feature.watch.voice.VoiceChatManager
import com.neekhar.pccontrol.feature.watch.voice.rememberVoiceJoinAction
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SeerrScreen(
    viewModel: SeerrViewModel,
    onBack: (() -> Unit)?,
    onOpenDetail: (mediaType: String, id: Int, seed: SeerrItem?) -> Unit,
    onPlayOnPhone: (jellyfinItemId: String?, tmdbId: Int?, mediaType: String?, season: Int?, episode: Int?, preferOffline: Boolean) -> Unit = { _, _, _, _, _, _ -> },
    onJoinSyncPlayOnPhone: (groupId: String, jellyfinItemId: String?, mediaType: String?) -> Unit = { _, _, _ -> },
    tvRemoteViewModel: TvRemoteViewModel? = null,
    onOpenTvRemote: () -> Unit = {},
    onOpenQuickConnect: (() -> Unit)? = null,
    voiceChatManager: VoiceChatManager? = null,
    mediaDetailPane: (@Composable (
        mediaType: String,
        id: Int,
        seed: SeerrItem?,
        onClosePane: () -> Unit,
        onSelectMedia: (String, Int, SeerrItem?) -> Unit,
        onSelectPerson: (Int, String, String?) -> Unit,
    ) -> Unit)? = null,
    personDetailPane: (@Composable (
        personId: Int,
        seedName: String?,
        seedProfilePath: String?,
        onClosePane: () -> Unit,
        onSelectMedia: (String, Int, SeerrItem?) -> Unit,
    ) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val offlineItems by viewModel.offlineDownloads.collectAsStateWithLifecycle()
    val tvState: TvRemoteUiState? = if (tvRemoteViewModel != null) {
        tvRemoteViewModel.uiState.collectAsStateWithLifecycle().value
    } else {
        null
    }
    val voiceState: VoiceCallUiState = if (voiceChatManager != null) {
        voiceChatManager.state.collectAsStateWithLifecycle().value
    } else {
        VoiceCallUiState()
    }
    val joinVoiceWithPermission = rememberVoiceJoinAction(voiceChatManager)
    val tvConnected = tvState?.connected == true
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val windowInfo = LocalPcWindowInfo.current
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val listState = rememberLazyListState()
    val searchFocusRequester = remember { FocusRequester() }
    var wasSearchMode by remember { mutableStateOf(state.isSearchMode) }
    var pendingDeleteItem by remember { mutableStateOf<OfflineWatchItem?>(null) }
    var confirmDeleteAll by remember { mutableStateOf(false) }

    // Two-pane selection state on Expanded windows (survives resize/DeX transitions)
    var paneKind by rememberSaveable { mutableStateOf<String?>(null) } // "media" | "person" | null
    var paneMediaType by rememberSaveable { mutableStateOf("movie") }
    var paneMediaId by rememberSaveable { mutableIntStateOf(0) }
    var panePersonId by rememberSaveable { mutableIntStateOf(0) }
    var panePersonName by rememberSaveable { mutableStateOf<String?>(null) }
    var panePersonProfile by rememberSaveable { mutableStateOf<String?>(null) }
    var paneMediaSeed by remember { mutableStateOf<SeerrItem?>(null) }

    val canShowInlineDetail = windowInfo.useTwoPane && mediaDetailPane != null
    val openDetailAdaptive: (String, Int, SeerrItem?) -> Unit = { mediaType, id, seed ->
        if (canShowInlineDetail) {
            paneMediaSeed = seed
            paneMediaType = mediaType
            paneMediaId = id
            paneKind = "media"
        } else {
            onOpenDetail(mediaType, id, seed)
        }
    }
    val showDetailPane = canShowInlineDetail && (
        (paneKind == "media" && paneMediaId > 0) ||
            (paneKind == "person" && panePersonId > 0 && personDetailPane != null)
        )

    val smartCast = rememberSmartCastController(
        tvRemoteViewModel = tvRemoteViewModel,
        onNoDevices = { msg -> viewModel.showPlayOnTvError(msg) },
    )

    val tryPlayOnlineOrOffline: (String?, Int?, String?, Int?, Int?) -> Unit = { jfId, tmdbId, mType, season, episode ->
        val local = viewModel.findCompletedOffline(jfId, tmdbId ?: 0, mType ?: "movie")
        if (local != null) {
            onPlayOnPhone(local.jellyfinItemId, null, local.mediaType, null, null, true)
        } else {
            onPlayOnPhone(jfId, tmdbId, mType, season, episode, false)
        }
    }

    LifecycleResumeEffect(viewModel) {
        viewModel.onScreenResume()
        viewModel.setWatchScreenVisible(true)
        viewModel.reprobeTailscaleIfVpnActive()
        viewModel.refreshHomeQuietly()
        onPauseOrDispose {
            viewModel.setWatchScreenVisible(false)
        }
    }

    if (tvRemoteViewModel != null) {
        LifecycleResumeEffect(tvRemoteViewModel) {
            tvRemoteViewModel.setMiniBarOwnerActive("seerr", true)
            onPauseOrDispose {
                tvRemoteViewModel.setMiniBarOwnerActive("seerr", false)
            }
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.openTvRemoteEvents.collect {
            tvRemoteViewModel?.notifyPlaybackStarted()
            onOpenTvRemote()
        }
    }

    val openWatchItem: (WatchItem) -> Unit = { item ->
        if (item.id > 0) {
            openDetailAdaptive(item.mediaType, item.id, item.toSeedItem(viewModel::resolveImageUrl))
        } else if (!item.jellyfinItemId.isNullOrBlank()) {
            tryPlayOnlineOrOffline(item.jellyfinItemId, null, item.mediaType, null, null)
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.openSurpriseEvents.collect { picked ->
            openWatchItem(picked)
        }
    }

    val tvPlayingNow = tvRemoteViewModel != null && tvState != null && tvState.isPlaying
    val reducedMotion = rememberReducedMotion()
    var showNowPlayingSlot by remember { mutableStateOf(tvPlayingNow) }
    LaunchedEffect(tvPlayingNow, reducedMotion) {
        if (tvPlayingNow) {
            showNowPlayingSlot = true
        } else if (showNowPlayingSlot) {
            if (!reducedMotion) {
                delay(PcMotion.FadeStandard.toLong() + 60L)
            }
            showNowPlayingSlot = false
        }
    }

    val matchedTvGroup = if (showNowPlayingSlot && tvRemoteViewModel != null && tvState != null) {
        SyncPlayHelpers.findGroupForTvSession(
            groups = state.syncPlayGroups.ifEmpty { tvState.syncPlayGroups },
            sessionId = tvState.session?.sessionId,
            nowPlayingItemId = tvState.session?.nowPlaying?.itemId,
            nowPlayingSeriesId = tvState.session?.nowPlaying?.seriesId,
            deviceName = tvState.deviceName,
        )
    } else {
        null
    }
    val unshownSyncPlayGroups = remember(state.syncPlayGroups, matchedTvGroup) {
        if (matchedTvGroup == null) {
            state.syncPlayGroups
        } else {
            state.syncPlayGroups.filterNot { it.groupId == matchedTvGroup.groupId }
        }
    }
    val showSyncPlayCards = unshownSyncPlayGroups.isNotEmpty() && !state.isSearchMode
    val searchBarIndex =
        (if (!state.tailscaleNotice.isNullOrBlank()) 1 else 0) +
            (if (!state.error.isNullOrBlank()) 1 else 0) +
            (if (showNowPlayingSlot && tvRemoteViewModel != null && tvState != null) 1 else 0) +
            (if (showSyncPlayCards) 1 else 0)

    val isDesktopInlineSearch = !windowInfo.isCompact
    var desktopSearchFocused by remember { mutableStateOf(false) }

    LaunchedEffect(state.isSearchMode, isDesktopInlineSearch) {
        if (isDesktopInlineSearch) {
            wasSearchMode = state.isSearchMode
            return@LaunchedEffect
        }
        if (state.isSearchMode && !wasSearchMode) {
            wasSearchMode = true
            withFrameNanos { }
            listState.animateScrollToItem(searchBarIndex)
            snapshotFlow {
                listState.layoutInfo.visibleItemsInfo.any { it.key == "search_bar" }
            }.first { it }
            withFrameNanos { }
            runCatching { searchFocusRequester.requestFocus() }
            keyboard?.show()
        } else if (!state.isSearchMode && wasSearchMode) {
            wasSearchMode = false
            focusManager.clearFocus()
            keyboard?.hide()
        }
    }

    val isSearchActive = state.isSearchMode || state.searchResults != null || state.query.isNotBlank()
    val exitSearch: () -> Unit = {
        focusManager.clearFocus()
        keyboard?.hide()
        viewModel.clearSearch()
    }

    BackHandler(enabled = showDetailPane || isSearchActive) {
        if (showDetailPane) {
            paneKind = null
        } else {
            exitSearch()
        }
    }

    val statusText = when {
        !state.playOnTvNotice.isNullOrBlank() -> state.playOnTvNotice
        !state.error.isNullOrBlank() -> "Offline"
        else -> null
    }
    val statusTone = if (!state.playOnTvNotice.isNullOrBlank()) PcTone.Ok else PcTone.Bad

    Row(
        modifier = modifier
            .fillMaxSize()
            .background(colors.bg)
            .then(
                if (!windowInfo.isCompact) {
                    Modifier.onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when {
                            event.key == Key.Escape -> {
                                when {
                                    showDetailPane -> {
                                        paneKind = null
                                        true
                                    }
                                    isSearchActive || desktopSearchFocused -> {
                                        exitSearch()
                                        true
                                    }
                                    else -> false
                                }
                            }
                            (event.isCtrlPressed && event.key == Key.K) ||
                                (!desktopSearchFocused && !event.isCtrlPressed && event.key == Key.Slash) -> {
                                if (!state.isSearchMode) viewModel.toggleSearchExpanded()
                                runCatching { searchFocusRequester.requestFocus() }
                                true
                            }
                            else -> false
                        }
                    }
                } else {
                    Modifier
                },
            ),
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .weight(if (showDetailPane) 0.54f else 1f)
                .fillMaxHeight(),
        ) {
            val browsePaneWidthDp = maxWidth.value.toInt()
            val gridColumns = AdaptiveLayoutMetrics.posterGridColumns(browsePaneWidthDp)
            val useDesktopBrowse = !windowInfo.isCompact
            val useDesktopMultiColumn = windowInfo.isDesktopLayout && browsePaneWidthDp >= 780
            val posterCardWidthDp = AdaptiveLayoutMetrics.watchPosterCardWidthDp(browsePaneWidthDp, windowInfo.isCompact)
            val continueCardWidthDp = AdaptiveLayoutMetrics.watchContinueCardWidthDp(browsePaneWidthDp, windowInfo.isCompact)
            val heroHeightDp = AdaptiveLayoutMetrics.watchHeroHeightDp(
                availableWidthDp = browsePaneWidthDp,
                windowHeightDp = windowInfo.heightDp,
                isCompact = windowInfo.isCompact,
            )
            val railItemGap = if (useDesktopBrowse) 12.dp else 10.dp

            PcScaffold(
                modifier = Modifier.fillMaxSize(),
                title = "Watch",
                statusText = statusText,
                statusTone = statusTone,
                showStatusDot = statusText != null,
                applyNavigationBarPadding = onBack != null,
                onBack = when {
                    isSearchActive -> ({ exitSearch() })
                    onBack != null -> onBack
                    else -> null
                },
                actions = {
                    if (isDesktopInlineSearch) {
                        DesktopWatchInlineSearchBox(
                            query = state.query,
                            searching = state.searching,
                            focusRequester = searchFocusRequester,
                            maxWidth = if (browsePaneWidthDp >= 960) 320.dp else 230.dp,
                            onFocusChange = { focused ->
                                desktopSearchFocused = focused
                                if (focused && !state.isSearchMode) {
                                    viewModel.toggleSearchExpanded()
                                }
                            },
                            onQueryChange = { q ->
                                if (!state.isSearchMode && q.isNotEmpty()) {
                                    viewModel.toggleSearchExpanded()
                                }
                                viewModel.onQueryChange(q)
                            },
                            onSearchSubmit = {
                                focusManager.clearFocus()
                                keyboard?.hide()
                                viewModel.submitSearch()
                            },
                            onClear = {
                                if (state.query.isNotEmpty()) {
                                    viewModel.onQueryChange("")
                                    runCatching { searchFocusRequester.requestFocus() }
                                } else {
                                    exitSearch()
                                }
                            },
                        )
                    } else {
                        PcIconButton(
                            icon = if (state.isSearchMode) Icons.Rounded.Close else Icons.Rounded.Search,
                            contentDescription = if (state.isSearchMode) "Close search" else "Search",
                            onClick = {
                                if (state.isSearchMode) {
                                    focusManager.clearFocus()
                                    keyboard?.hide()
                                }
                                viewModel.toggleSearchExpanded()
                            },
                            tint = if (state.isSearchMode) colors.accent else colors.text,
                            containerColor = if (state.isSearchMode) colors.accentSoft else Color.Transparent,
                        )
                    }
                    if (tvRemoteViewModel != null) {
                        PcIconButton(
                            icon = Icons.Rounded.Tv,
                            contentDescription = "Open TV Remote",
                            onClick = onOpenTvRemote,
                            tint = when {
                                tvState?.isPlaying == true -> colors.accent
                                tvConnected -> colors.text
                                else -> colors.textDim
                            },
                            containerColor = when {
                                tvState?.isPlaying == true -> colors.accentSoft
                                tvConnected -> colors.surface
                                else -> Color.Transparent
                            },
                        )
                    }
                    if (onOpenQuickConnect != null && !state.isSearchMode) {
                        PcIconButton(
                            icon = Icons.Rounded.Devices,
                            contentDescription = "Quick Connect a device",
                            onClick = onOpenQuickConnect,
                            tint = colors.textDim,
                        )
                    }
                },
                listState = listState,
            ) { innerPadding ->
        val topPad = innerPadding.calculateTopPadding()
        val pullState = rememberPullToRefreshState()
        PullToRefreshBox(
            isRefreshing = state.refreshing,
            onRefresh = {
                viewModel.refresh()
                tvRemoteViewModel?.refreshNow(userInitiated = false)
            },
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
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    top = topPad,
                    bottom = 36.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                if (!state.tailscaleNotice.isNullOrBlank()) {
                    item(key = "tailscale_notice") {
                        Box(modifier = Modifier.padding(horizontal = PcDimens.ScreenPad)) {
                            PcErrorBanner(
                                title = "Tailscale required",
                                message = state.tailscaleNotice,
                                tone = PcTone.Warn,
                                actionLabel = "Dismiss",
                                onAction = viewModel::dismissTailscaleNotice,
                            )
                        }
                    }
                }

                if (!state.error.isNullOrBlank()) {
                    item(key = "error") {
                        Box(modifier = Modifier.padding(horizontal = PcDimens.ScreenPad)) {
                            PcErrorBanner(title = "Watch", message = state.error)
                        }
                    }
                }

                if (showNowPlayingSlot && tvRemoteViewModel != null && tvState != null) {
                    item(key = "tv_now_playing_bar") {
                        Box(modifier = Modifier.padding(horizontal = PcDimens.ScreenPad)) {
                            TvNowPlayingBar(
                                state = tvState,
                                resolveImageUrl = tvRemoteViewModel::resolveImageUrl,
                                onTogglePlayPause = tvRemoteViewModel::togglePlayPause,
                                onOpenRemote = onOpenTvRemote,
                                onSkipSegment = { seg -> tvRemoteViewModel.seekToPositionMs(seg.endMs) },
                                syncPlayGroup = matchedTvGroup,
                                voiceState = voiceState,
                                onToggleVoice = if (voiceChatManager != null) {
                                    { group: SyncPlayOpenGroup ->
                                        if (!voiceState.isActive) {
                                            joinVoiceWithPermission(
                                                group.groupId,
                                                group.nowPlayingTitle ?: group.groupName,
                                            )
                                        }
                                    }
                                } else {
                                    null
                                },
                            )
                        }
                    }
                }

                // Active SyncPlay Room Card(s) for rooms not already represented by the TV Now Playing bar
                if (showSyncPlayCards) {
                    item(key = "syncplay_watch_parties") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = PcDimens.ScreenPad),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            PcSectionLabel(label = "Watch parties")
                            unshownSyncPlayGroups.forEach { group ->
                                ActiveSyncPlayRoomCard(
                                    group = group,
                                    voiceState = voiceState,
                                    onJoinVoice = {
                                        joinVoiceWithPermission(
                                            group.groupId,
                                            group.nowPlayingTitle ?: group.groupName,
                                        )
                                    },
                                    onOpenTvRemote = if (tvRemoteViewModel != null && (group.hasProjectorParticipant || tvPlayingNow)) {
                                        onOpenTvRemote
                                    } else {
                                        null
                                    },
                                    onWatchOnPhone = if (!group.nowPlayingItemId.isNullOrBlank()) {
                                        {
                                            onJoinSyncPlayOnPhone(
                                                group.groupId,
                                                group.nowPlayingItemId,
                                                group.nowPlayingMediaType,
                                            )
                                        }
                                    } else {
                                        null
                                    },
                                )
                            }
                        }
                    }
                }

                // Expandable native search bar (mobile) & recent searches
                if (state.isSearchMode) {
                    if (!isDesktopInlineSearch) {
                        item(key = "search_bar") {
                            Box(modifier = Modifier.padding(horizontal = PcDimens.ScreenPad)) {
                                SeerrSearchBar(
                                    query = state.query,
                                    searching = state.searching,
                                    focusRequester = searchFocusRequester,
                                    onQueryChange = viewModel::onQueryChange,
                                    onSearchSubmit = {
                                        focusManager.clearFocus()
                                        keyboard?.hide()
                                        viewModel.submitSearch()
                                    },
                                    onClear = {
                                        viewModel.onQueryChange("")
                                        runCatching { searchFocusRequester.requestFocus() }
                                    },
                                )
                            }
                        }
                    }

                    if (state.query.isBlank() && state.searchResults == null && state.recentSearches.isNotEmpty()) {
                        item(key = "recent_searches") {
                            Box(
                                modifier = Modifier
                                    .padding(horizontal = PcDimens.ScreenPad)
                                    .then(if (useDesktopBrowse) Modifier.widthIn(max = 560.dp) else Modifier),
                            ) {
                                SeerrRecentSearchesSection(
                                    entries = state.recentSearches,
                                    onSelect = { entry ->
                                        focusManager.clearFocus()
                                        keyboard?.hide()
                                        viewModel.selectRecentSearch(entry)
                                    },
                                    onRemove = viewModel::removeRecentSearch,
                                    onClearAll = viewModel::clearRecentSearches,
                                )
                            }
                        }
                    }
                }

                // Active search results view
                if (state.searchResults != null) {
                    val allResults = state.searchResults!!
                    val filtered = state.filteredSearchResults

                    if (allResults.isNotEmpty()) {
                        val visibleSearchFilters = SeerrSearchMediaFilter.entries.mapNotNull { filter ->
                            val count = when (filter) {
                                SeerrSearchMediaFilter.ALL -> allResults.size
                                SeerrSearchMediaFilter.MOVIE -> allResults.count { it.isMovie }
                                SeerrSearchMediaFilter.TV -> allResults.count { it.isTv }
                                SeerrSearchMediaFilter.COLLECTION -> allResults.count { it.isCollection }
                            }
                            if (filter == SeerrSearchMediaFilter.ALL || count > 0) filter to count else null
                        }
                        item(key = "search_filters") {
                            val searchFilterState = rememberLazyListState()
                            LazyRow(
                                state = searchFilterState,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .pcHorizontalWheelScroll(searchFilterState),
                                contentPadding = PaddingValues(horizontal = PcDimens.ScreenPad),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                items(visibleSearchFilters, key = { it.first.name }) { (filter, count) ->
                                    SeerrFilterChip(
                                        label = filter.label,
                                        count = count,
                                        selected = state.searchMediaFilter == filter,
                                        onClick = { viewModel.selectSearchMediaFilter(filter) },
                                    )
                                }
                            }
                        }
                    }

                    item(key = "results_header") {
                        Box(modifier = Modifier.padding(horizontal = PcDimens.ScreenPad)) {
                            PcSectionLabel(label = "Results")
                        }
                    }

                    if (filtered.isEmpty()) {
                        item(key = "no_matches") {
                            Box(modifier = Modifier.padding(horizontal = PcDimens.ScreenPad)) {
                                PcCard(modifier = Modifier.fillMaxWidth()) {
                                    PcEmptyState(
                                        icon = Icons.Rounded.Search,
                                        title = "No matches",
                                        body = "Try a different title or media filter",
                                    )
                                }
                            }
                        }
                    } else {
                        val gridRows = filtered.chunked(gridColumns)
                        items(
                            items = gridRows,
                            key = { row ->
                                "search_grid:" + row.joinToString(",") { "${it.mediaType}:${it.id}" }
                            },
                        ) { rowItems ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = PcDimens.ScreenPad),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                for (item in rowItems) {
                                    SeerrPosterGridCard(
                                        item = item,
                                        onClick = {
                                            viewModel.recordSearchQuery()
                                            if (item.isCollection) {
                                                viewModel.openCollection(item.id, item.title, item.poster)
                                            } else {
                                                openDetailAdaptive(item.mediaType, item.id, item)
                                            }
                                        },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                repeat(gridColumns - rowItems.size) {
                                    Spacer(modifier = Modifier.weight(1f))
                                }
                            }
                        }
                    }
                } else {
                    // Top filter pill strip: All · In Library · Downloads · Movies · TV · Requests
                    item(key = "watch_tabs") {
                        val tabsListState = rememberLazyListState()
                        LazyRow(
                            state = tabsListState,
                            modifier = Modifier
                                .fillMaxWidth()
                                .pcHorizontalWheelScroll(tabsListState),
                            contentPadding = PaddingValues(horizontal = PcDimens.ScreenPad),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(WatchTab.entries.filter { it != WatchTab.MY_LIST }, key = { it.id }) { tab ->
                                val badgeCount = when (tab) {
                                    WatchTab.DOWNLOADS -> offlineItems.size.takeIf { it > 0 }
                                    WatchTab.REQUESTS -> state.pendingRequestsBadge.takeIf { it > 0 }
                                    WatchTab.LIBRARY -> state.watchHome?.libraryCount?.takeIf { it > 0 }
                                    else -> null
                                }
                                SeerrFilterChip(
                                    label = tab.label,
                                    count = badgeCount,
                                    selected = state.activeTab == tab,
                                    onClick = { viewModel.selectTab(tab) },
                                )
                            }
                            item(key = "surprise_me_top_chip") {
                                WatchSurpriseChip(
                                    loading = state.loadingSurprise,
                                    onClick = viewModel::pickSurpriseMovie,
                                )
                            }
                        }
                    }

                    when (state.activeTab) {
                        WatchTab.ALL -> {
                            val home = state.watchHome
                            if (home == null && state.loadingHome) {
                                item(key = "home_hero_skeleton") {
                                    WatchHeroSkeleton(
                                        heightDp = heroHeightDp,
                                        desktopInset = useDesktopBrowse,
                                    )
                                }
                                items(2, key = { "home_rail_skel_$it" }) {
                                    WatchRailSkeleton(columns = if (useDesktopBrowse) gridColumns.coerceAtMost(6) else 3)
                                }
                            } else if (home != null) {
                                // 1. Hero Carousel (edge-to-edge on phone, rounded cinematic banner on DeX)
                                val heroItems = home.effectiveHeroItems
                                if (heroItems.isNotEmpty()) {
                                    val activeTvName = tvState?.connectedDeviceName?.takeIf { it.isNotBlank() }
                                        ?: tvState?.selectedDeviceName?.takeIf { sel ->
                                            sel.isNotBlank() && tvState.availableDevices.any {
                                                it.deviceName.equals(sel, ignoreCase = true)
                                            }
                                        }
                                        ?: tvState?.availableDevices?.firstOrNull()?.deviceName?.takeIf { it.isNotBlank() }
                                        ?: tvState?.projectorName?.takeIf { it.isNotBlank() }
                                        ?: "Lumio Arc 7"
                                    item(key = "hero_carousel") {
                                        WatchHeroCarousel(
                                            items = heroItems,
                                            playingOnTvKey = state.playingOnTvKey,
                                            busyMovieId = state.busyMovieId,
                                            projectorPrimaryEnabled = tvRemoteViewModel != null,
                                            activeTvName = activeTvName,
                                            heroHeightDp = heroHeightDp,
                                            desktopStyle = useDesktopBrowse,
                                            resolveImageUrl = viewModel::resolveImageUrl,
                                            findCompletedOffline = viewModel::findCompletedOffline,
                                            onPlayOnPhone = { hero, heroOffline ->
                                                val targetJfId = hero.resumeJellyfinItemId?.takeIf { it.isNotBlank() }
                                                    ?: heroOffline?.jellyfinItemId
                                                    ?: hero.jellyfinItemId
                                                val targetType = if (hero.isTv && !hero.resumeJellyfinItemId.isNullOrBlank()) {
                                                    "episode"
                                                } else {
                                                    hero.mediaType
                                                }
                                                tryPlayOnlineOrOffline(
                                                    targetJfId,
                                                    hero.id.takeIf { it > 0 },
                                                    targetType,
                                                    null,
                                                    null,
                                                )
                                            },
                                            onPlayOnTv = { hero, forcePicker ->
                                                smartCast.cast(forcePicker = forcePicker) { picked ->
                                                    viewModel.playHeroOnTv(
                                                        item = hero,
                                                        sessionId = picked?.sessionId,
                                                        deviceName = picked?.deviceName,
                                                    )
                                                }
                                            },
                                            onRequest = { hero ->
                                                if (hero.isMovie && SeerrHelpers.isRequestableMovie(hero.status)) {
                                                    viewModel.requestMovie(hero.id)
                                                } else {
                                                    openWatchItem(hero)
                                                }
                                            },
                                            onOpenDetail = { hero -> openWatchItem(hero) },
                                        )
                                    }
                                }

                                // 2. Continue Watching horizontal rail
                                if (home.continueWatching.isNotEmpty()) {
                                    item(key = "cw_header") {
                                        Box(modifier = Modifier.padding(horizontal = PcDimens.ScreenPad)) {
                                            PcSectionLabel(label = "Continue watching")
                                        }
                                    }
                                    item(key = "cw_rail") {
                                        val cwListState = rememberLazyListState()
                                        PcDesktopHorizontalCarousel(listState = cwListState) {
                                            LazyRow(
                                                state = cwListState,
                                                modifier = Modifier.fillMaxWidth(),
                                                contentPadding = PaddingValues(horizontal = PcDimens.ScreenPad),
                                                horizontalArrangement = Arrangement.spacedBy(railItemGap),
                                            ) {
                                                items(
                                                    items = home.continueWatching,
                                                    key = { "cw:${it.jellyfinItemId}" },
                                                ) { cw ->
                                                    WatchContinueCard(
                                                        item = cw,
                                                        resolveImageUrl = viewModel::resolveImageUrl,
                                                        tvConnected = tvConnected,
                                                        busyPlayOnTv = state.playingOnTvKey == "cw:${cw.jellyfinItemId}",
                                                        cardWidthDp = continueCardWidthDp,
                                                        onPlayOnPhone = {
                                                            tryPlayOnlineOrOffline(
                                                                cw.jellyfinItemId,
                                                                cw.id.takeIf { it > 0 },
                                                                if (cw.isTv) "episode" else "movie",
                                                                cw.seasonNumber,
                                                                cw.episodeNumber,
                                                            )
                                                        },
                                                        onOpenDetail = {
                                                            if (cw.id > 0) {
                                                                openDetailAdaptive(
                                                                    cw.mediaType,
                                                                    cw.id,
                                                                    cw.toSeedItem(viewModel::resolveImageUrl),
                                                                )
                                                            } else {
                                                                tryPlayOnlineOrOffline(
                                                                    cw.jellyfinItemId,
                                                                    null,
                                                                    if (cw.isTv) "episode" else "movie",
                                                                    cw.seasonNumber,
                                                                    cw.episodeNumber,
                                                                )
                                                            }
                                                        },
                                                        onPlayOnTv = { forcePicker ->
                                                            smartCast.cast(forcePicker = forcePicker) { picked ->
                                                                viewModel.playContinueOnTv(
                                                                    item = cw,
                                                                    sessionId = picked?.sessionId,
                                                                    deviceName = picked?.deviceName,
                                                                )
                                                            }
                                                        },
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }

                                // 3. Recently Added horizontal poster rail
                                if (home.recentlyAdded.isNotEmpty()) {
                                    item(key = "recent_header") {
                                        Box(modifier = Modifier.padding(horizontal = PcDimens.ScreenPad)) {
                                            PcSectionLabel(
                                                label = "Recently added",
                                                trailing = {
                                                    WatchRailSeeAllButton(
                                                        label = "See all",
                                                        onClick = { viewModel.selectTab(WatchTab.LIBRARY) },
                                                    )
                                                },
                                            )
                                        }
                                    }
                                    item(key = "recent_rail") {
                                        val recentListState = rememberLazyListState()
                                        PcDesktopHorizontalCarousel(listState = recentListState) {
                                            LazyRow(
                                                state = recentListState,
                                                modifier = Modifier.fillMaxWidth(),
                                                contentPadding = PaddingValues(horizontal = PcDimens.ScreenPad),
                                                horizontalArrangement = Arrangement.spacedBy(railItemGap),
                                            ) {
                                                items(
                                                    items = home.recentlyAdded,
                                                    key = { "latest:${it.jellyfinItemId ?: it.id}" },
                                                ) { item ->
                                                    WatchPosterRailCard(
                                                        item = item,
                                                        resolveImageUrl = viewModel::resolveImageUrl,
                                                        cardWidthDp = posterCardWidthDp,
                                                        onClick = { openWatchItem(item) },
                                                        onPlay = if (item.status == SeerrStatus.AVAILABLE || !item.jellyfinItemId.isNullOrBlank()) {
                                                            {
                                                                tryPlayOnlineOrOffline(
                                                                    item.jellyfinItemId,
                                                                    item.id.takeIf { it > 0 },
                                                                    item.mediaType,
                                                                    null,
                                                                    null,
                                                                )
                                                            }
                                                        } else {
                                                            null
                                                        },
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }

                                // 4. Downloading Now compact rail (only shown when active downloads exist)
                                if (home.downloads.isNotEmpty()) {
                                    item(key = "dl_header") {
                                        Box(modifier = Modifier.padding(horizontal = PcDimens.ScreenPad)) {
                                            PcSectionLabel(label = "Downloading now")
                                        }
                                    }
                                    item(key = "dl_rail") {
                                        val dlListState = rememberLazyListState()
                                        PcDesktopHorizontalCarousel(listState = dlListState) {
                                            LazyRow(
                                                state = dlListState,
                                                modifier = Modifier.fillMaxWidth(),
                                                contentPadding = PaddingValues(horizontal = PcDimens.ScreenPad),
                                                horizontalArrangement = Arrangement.spacedBy(railItemGap),
                                            ) {
                                                items(
                                                    items = home.downloads,
                                                    key = { "dl:${it.mediaType}:${it.tmdbId}" },
                                                ) { dl ->
                                                    WatchDownloadRailCard(
                                                        item = dl,
                                                        onClick = {
                                                            if (dl.tmdbId > 0) {
                                                                openDetailAdaptive(dl.mediaType, dl.tmdbId, dl.toSeedItem())
                                                            }
                                                        },
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }

                                // 5. Discovery Carousels (Trending, Popular Movies, Popular TV, Upcoming, Genres, Networks)
                                home.rails.forEach { rail ->
                                    val isMyListRail = rail.id == "watchlist" ||
                                        rail.id == "my_list" ||
                                        rail.title.equals("My List", ignoreCase = true)
                                    if (rail.items.isNotEmpty() && !isMyListRail) {
                                        item(key = "rail_header:${rail.id}") {
                                            Box(modifier = Modifier.padding(horizontal = PcDimens.ScreenPad)) {
                                                PcSectionLabel(
                                                    label = rail.title,
                                                    trailing = if (rail.id != "trending" && rail.id != "upcoming_movies") {
                                                        {
                                                            WatchRailSeeAllButton(
                                                                label = "See all",
                                                                onClick = { viewModel.openRailSeeAll(rail) },
                                                            )
                                                        }
                                                    } else {
                                                        null
                                                    },
                                                )
                                            }
                                        }
                                        item(key = "rail_row:${rail.id}") {
                                            val railListState = rememberLazyListState()
                                            PcDesktopHorizontalCarousel(listState = railListState) {
                                                LazyRow(
                                                    state = railListState,
                                                    modifier = Modifier.fillMaxWidth(),
                                                    contentPadding = PaddingValues(horizontal = PcDimens.ScreenPad),
                                                    horizontalArrangement = Arrangement.spacedBy(railItemGap),
                                                ) {
                                                    items(
                                                        items = rail.items,
                                                        key = { "${rail.id}:${it.mediaType}:${it.id}" },
                                                    ) { item ->
                                                        WatchPosterRailCard(
                                                            item = item,
                                                            resolveImageUrl = viewModel::resolveImageUrl,
                                                            cardWidthDp = posterCardWidthDp,
                                                            onClick = { openWatchItem(item) },
                                                            onPlay = if (item.status == SeerrStatus.AVAILABLE || !item.jellyfinItemId.isNullOrBlank()) {
                                                                {
                                                                    tryPlayOnlineOrOffline(
                                                                        item.jellyfinItemId,
                                                                        item.id.takeIf { it > 0 },
                                                                        item.mediaType,
                                                                        null,
                                                                        null,
                                                                    )
                                                                }
                                                            } else {
                                                                null
                                                            },
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            } else {
                                item(key = "home_empty") {
                                    Box(modifier = Modifier.padding(horizontal = PcDimens.ScreenPad)) {
                                        PcCard(modifier = Modifier.fillMaxWidth()) {
                                            PcEmptyState(
                                                icon = Icons.Rounded.Movie,
                                                title = "Nothing to show yet",
                                                body = "Pull to refresh or use Search above to find movies and TV shows",
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        WatchTab.DOWNLOADS -> {
                            val activeList = offlineItems.filter { it.isInProgressOrPaused }
                            val completedList = offlineItems.filter { it.isCompleted }
                            val watchedList = completedList.filter { it.isWatched }
                            val watchedBytes = watchedList.sumOf { it.downloadedBytes.coerceAtLeast(0L) }

                            if (useDesktopMultiColumn && offlineItems.isNotEmpty()) {
                                item(key = "offline_desktop_summary_row") {
                                    val totalBytes = viewModel.offlineStorageBytes()
                                    val summaryText = WatchOfflineHelpers.formatStorageSummary(
                                        totalBytes = totalBytes,
                                        completedCount = completedList.size,
                                    )
                                    Box(modifier = Modifier.padding(horizontal = PcDimens.ScreenPad)) {
                                        PcDesktopTwoColumnRow(
                                            useTwoColumns = true,
                                            horizontalGap = 12.dp,
                                            left = {
                                                PcCard(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                                                ) {
                                                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                                        Row(
                                                            modifier = Modifier.fillMaxWidth(),
                                                            verticalAlignment = Alignment.CenterVertically,
                                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                                        ) {
                                                            Icon(
                                                                imageVector = Icons.Rounded.OfflinePin,
                                                                contentDescription = null,
                                                                tint = colors.accent,
                                                                modifier = Modifier.size(20.dp),
                                                            )
                                                            Column(
                                                                modifier = Modifier.weight(1f),
                                                                verticalArrangement = Arrangement.spacedBy(2.dp),
                                                            ) {
                                                                Text(
                                                                    text = "Offline storage",
                                                                    color = colors.text,
                                                                    style = type.cardTitle,
                                                                )
                                                                Text(
                                                                    text = summaryText,
                                                                    color = colors.textDim,
                                                                    style = type.caption.tabular(),
                                                                )
                                                            }
                                                            PcButton(
                                                                label = "Delete all",
                                                                onClick = { confirmDeleteAll = true },
                                                                variant = PcButtonVariant.Danger,
                                                                compact = true,
                                                            )
                                                        }
                                                        if (watchedList.isNotEmpty()) {
                                                            PcButton(
                                                                label = "Free up watched (${WatchOfflineHelpers.formatBytes(watchedBytes)})",
                                                                onClick = viewModel::freeUpWatchedDownloads,
                                                                variant = PcButtonVariant.Subtle,
                                                                icon = Icons.Rounded.DeleteSweep,
                                                                compact = true,
                                                            )
                                                        }
                                                    }
                                                }
                                            },
                                            right = {
                                                SmartDownloadsCard(
                                                    enabled = state.smartDownloadsEnabled,
                                                    keepCount = state.smartDownloadsKeepCount,
                                                    autoDeleteDays = state.smartDownloadsAutoDeleteDays,
                                                    profile = state.watchDownloadProfile,
                                                    onToggleEnabled = viewModel::setSmartDownloadsEnabled,
                                                    onSelectKeepCount = viewModel::setSmartDownloadsKeepCount,
                                                    onSelectAutoDeleteDays = viewModel::setSmartDownloadsAutoDeleteDays,
                                                    onSelectProfile = viewModel::setSmartDownloadsProfile,
                                                )
                                            },
                                        )
                                    }
                                }
                            } else {
                                if (offlineItems.isNotEmpty()) {
                                    item(key = "offline_storage_header") {
                                        val totalBytes = viewModel.offlineStorageBytes()
                                        val summaryText = WatchOfflineHelpers.formatStorageSummary(
                                            totalBytes = totalBytes,
                                            completedCount = completedList.size,
                                        )
                                        Box(modifier = Modifier.padding(horizontal = PcDimens.ScreenPad)) {
                                            PcCard(
                                                modifier = Modifier.fillMaxWidth(),
                                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                                            ) {
                                                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                                    Row(
                                                        modifier = Modifier.fillMaxWidth(),
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                                    ) {
                                                        Icon(
                                                            imageVector = Icons.Rounded.OfflinePin,
                                                            contentDescription = null,
                                                            tint = colors.accent,
                                                            modifier = Modifier.size(20.dp),
                                                        )
                                                        Column(
                                                            modifier = Modifier.weight(1f),
                                                            verticalArrangement = Arrangement.spacedBy(2.dp),
                                                        ) {
                                                            Text(
                                                                text = "Offline storage",
                                                                color = colors.text,
                                                                style = type.cardTitle,
                                                            )
                                                            Text(
                                                                text = summaryText,
                                                                color = colors.textDim,
                                                                style = type.caption.tabular(),
                                                            )
                                                        }
                                                        PcButton(
                                                            label = "Delete all",
                                                            onClick = { confirmDeleteAll = true },
                                                            variant = PcButtonVariant.Danger,
                                                            compact = true,
                                                        )
                                                    }
                                                    if (watchedList.isNotEmpty()) {
                                                        PcButton(
                                                            label = "Free up watched (${WatchOfflineHelpers.formatBytes(watchedBytes)})",
                                                            onClick = viewModel::freeUpWatchedDownloads,
                                                            variant = PcButtonVariant.Subtle,
                                                            icon = Icons.Rounded.DeleteSweep,
                                                            compact = true,
                                                            modifier = Modifier.fillMaxWidth(),
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }

                                item(key = "smart_downloads_card") {
                                    Box(
                                        modifier = Modifier
                                            .padding(horizontal = PcDimens.ScreenPad)
                                            .then(if (useDesktopBrowse) Modifier.widthIn(max = 760.dp) else Modifier),
                                    ) {
                                        SmartDownloadsCard(
                                            enabled = state.smartDownloadsEnabled,
                                            keepCount = state.smartDownloadsKeepCount,
                                            autoDeleteDays = state.smartDownloadsAutoDeleteDays,
                                            profile = state.watchDownloadProfile,
                                            onToggleEnabled = viewModel::setSmartDownloadsEnabled,
                                            onSelectKeepCount = viewModel::setSmartDownloadsKeepCount,
                                            onSelectAutoDeleteDays = viewModel::setSmartDownloadsAutoDeleteDays,
                                            onSelectProfile = viewModel::setSmartDownloadsProfile,
                                        )
                                    }
                                }
                            }

                            if (activeList.isNotEmpty()) {
                                item(key = "offline_active_header") {
                                    Box(modifier = Modifier.padding(horizontal = PcDimens.ScreenPad)) {
                                        PcSectionLabel(label = "Downloading")
                                    }
                                }
                                if (useDesktopMultiColumn) {
                                    val activeRows = activeList.chunked(2)
                                    items(
                                        items = activeRows,
                                        key = { row -> "off_act_row:" + row.joinToString(",") { it.jellyfinItemId } },
                                    ) { rowItems ->
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = PcDimens.ScreenPad),
                                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                                        ) {
                                            rowItems.forEach { dl ->
                                                Box(modifier = Modifier.weight(1f)) {
                                                    WatchOfflineActiveCard(
                                                        item = dl,
                                                        onPause = { viewModel.pauseOfflineDownload(dl.jellyfinItemId) },
                                                        onResume = { viewModel.resumeOfflineDownload(dl.jellyfinItemId) },
                                                        onCancel = { viewModel.cancelOfflineDownload(dl.jellyfinItemId) },
                                                    )
                                                }
                                            }
                                            if (rowItems.size == 1) Spacer(modifier = Modifier.weight(1f))
                                        }
                                    }
                                } else {
                                    items(activeList, key = { "off_act:${it.jellyfinItemId}" }) { dl ->
                                        Box(modifier = Modifier.padding(horizontal = PcDimens.ScreenPad)) {
                                            WatchOfflineActiveCard(
                                                item = dl,
                                                onPause = { viewModel.pauseOfflineDownload(dl.jellyfinItemId) },
                                                onResume = { viewModel.resumeOfflineDownload(dl.jellyfinItemId) },
                                                onCancel = { viewModel.cancelOfflineDownload(dl.jellyfinItemId) },
                                            )
                                        }
                                    }
                                }
                            }

                            if (completedList.isNotEmpty()) {
                                item(key = "offline_done_header") {
                                    Box(modifier = Modifier.padding(horizontal = PcDimens.ScreenPad)) {
                                        PcSectionLabel(label = "Downloaded")
                                    }
                                }
                                if (useDesktopMultiColumn) {
                                    val doneRows = completedList.chunked(2)
                                    items(
                                        items = doneRows,
                                        key = { row -> "off_done_row:" + row.joinToString(",") { it.jellyfinItemId } },
                                    ) { rowItems ->
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = PcDimens.ScreenPad),
                                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                                        ) {
                                            rowItems.forEach { dl ->
                                                Box(modifier = Modifier.weight(1f)) {
                                                    WatchOfflineCompletedCard(
                                                        item = dl,
                                                        onPlay = {
                                                            onPlayOnPhone(
                                                                dl.jellyfinItemId,
                                                                dl.tmdbId.takeIf { it > 0 },
                                                                dl.mediaType,
                                                                dl.seasonNumber,
                                                                dl.episodeNumber,
                                                                true,
                                                            )
                                                        },
                                                        onDelete = { pendingDeleteItem = dl },
                                                    )
                                                }
                                            }
                                            if (rowItems.size == 1) Spacer(modifier = Modifier.weight(1f))
                                        }
                                    }
                                } else {
                                    items(completedList, key = { "off_done:${it.jellyfinItemId}" }) { dl ->
                                        Box(modifier = Modifier.padding(horizontal = PcDimens.ScreenPad)) {
                                            WatchOfflineCompletedCard(
                                                item = dl,
                                                onPlay = {
                                                    onPlayOnPhone(
                                                        dl.jellyfinItemId,
                                                        dl.tmdbId.takeIf { it > 0 },
                                                        dl.mediaType,
                                                        dl.seasonNumber,
                                                        dl.episodeNumber,
                                                        true,
                                                    )
                                                },
                                                onDelete = { pendingDeleteItem = dl },
                                            )
                                        }
                                    }
                                }
                            }

                            if (offlineItems.isEmpty()) {
                                item(key = "offline_empty") {
                                    Box(
                                        modifier = Modifier
                                            .padding(horizontal = PcDimens.ScreenPad)
                                            .then(if (useDesktopBrowse) Modifier.widthIn(max = 760.dp) else Modifier),
                                    ) {
                                        PcCard(modifier = Modifier.fillMaxWidth()) {
                                            PcEmptyState(
                                                icon = Icons.Rounded.Download,
                                                title = "No offline downloads",
                                                body = "Download movies or episodes over Tailscale to watch anywhere, even without internet",
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        WatchTab.LIBRARY, WatchTab.MOVIES, WatchTab.TV, WatchTab.MY_LIST -> {
                            // Sub-filters for In Library (media type + sort)
                            if (state.activeTab == WatchTab.LIBRARY) {
                                item(key = "library_filters") {
                                    val libFilterState = rememberLazyListState()
                                    LazyRow(
                                        state = libFilterState,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .pcHorizontalWheelScroll(libFilterState),
                                        contentPadding = PaddingValues(horizontal = PcDimens.ScreenPad),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        items(WatchLibraryFilter.entries, key = { "lf:${it.name}" }) { f ->
                                            SeerrFilterChip(
                                                label = f.label,
                                                selected = state.libraryFilter == f,
                                                onClick = { viewModel.selectLibraryFilter(f) },
                                            )
                                        }
                                        items(WatchLibrarySort.entries, key = { "ls:${it.name}" }) { s ->
                                            SeerrFilterChip(
                                                label = s.label,
                                                selected = state.librarySort == s,
                                                onClick = { viewModel.selectLibrarySort(s) },
                                            )
                                        }
                                        item(key = "library_surprise_chip") {
                                            WatchSurpriseChip(
                                                loading = state.loadingSurprise,
                                                onClick = viewModel::pickSurpriseMovie,
                                            )
                                        }
                                    }
                                }

                                // Library Box Sets ("Collections" horizontal rail)
                                if (state.libraryCollections.isNotEmpty() && state.libraryFilter != WatchLibraryFilter.TV) {
                                    item(key = "library_collections_rail") {
                                        val collectionsListState = rememberLazyListState()
                                        Column(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Box(modifier = Modifier.padding(horizontal = PcDimens.ScreenPad)) {
                                                PcSectionLabel(label = "Collections")
                                            }
                                            PcDesktopHorizontalCarousel(listState = collectionsListState) {
                                                LazyRow(
                                                    state = collectionsListState,
                                                    modifier = Modifier.fillMaxWidth(),
                                                    contentPadding = PaddingValues(horizontal = PcDimens.ScreenPad),
                                                    horizontalArrangement = Arrangement.spacedBy(railItemGap),
                                                ) {
                                                    items(
                                                        items = state.libraryCollections,
                                                        key = { "boxset:${it.id}" },
                                                    ) { boxSet ->
                                                        WatchBoxSetRailCard(
                                                            boxSet = boxSet,
                                                            resolveImageUrl = viewModel::resolveImageUrl,
                                                            cardWidthDp = posterCardWidthDp,
                                                            onClick = { viewModel.openLibraryBoxSet(boxSet) },
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            // Active Network chip or Genre chips for Movies / TV
                            if (state.activeTab == WatchTab.MOVIES || state.activeTab == WatchTab.TV) {
                                if (!state.selectedNetworkLabel.isNullOrBlank()) {
                                    item(key = "network_filter_chip") {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = PcDimens.ScreenPad),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            SeerrFilterChip(
                                                label = "${state.selectedNetworkLabel}  ×",
                                                selected = true,
                                                onClick = viewModel::clearNetworkFilter,
                                            )
                                        }
                                    }
                                } else if (state.discoverGenres.isNotEmpty()) {
                                    item(key = "genre_chips") {
                                        val genreListState = rememberLazyListState()
                                        LazyRow(
                                            state = genreListState,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .pcHorizontalWheelScroll(genreListState),
                                            contentPadding = PaddingValues(horizontal = PcDimens.ScreenPad),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            item(key = "genre_all") {
                                                SeerrFilterChip(
                                                    label = "All genres",
                                                    selected = state.selectedGenreId == null,
                                                    onClick = { viewModel.selectGenre(null) },
                                                )
                                            }
                                            items(state.discoverGenres, key = { "g:${it.id}" }) { genre ->
                                                SeerrFilterChip(
                                                    label = genre.name,
                                                    selected = state.selectedGenreId == genre.id,
                                                    onClick = { viewModel.selectGenre(genre.id) },
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            val items = state.discoverItems
                            when {
                                state.loadingDiscover && items == null -> {
                                    items(3, key = { "disc_skel_$it" }) {
                                        WatchGridRowSkeleton(columns = gridColumns)
                                    }
                                }
                                items.isNullOrEmpty() -> {
                                    item(key = "discover_empty") {
                                        Box(modifier = Modifier.padding(horizontal = PcDimens.ScreenPad)) {
                                            PcCard(modifier = Modifier.fillMaxWidth()) {
                                                val emptyTitle = when (state.activeTab) {
                                                    WatchTab.MY_LIST -> "Your list is empty"
                                                    WatchTab.LIBRARY -> "Library is empty"
                                                    else -> "Nothing found"
                                                }
                                                val emptyBody = when (state.activeTab) {
                                                    WatchTab.MY_LIST -> "Tap + My List on any movie or TV show to save it here"
                                                    WatchTab.LIBRARY -> "Available titles in Jellyfin will appear here"
                                                    else -> "Try choosing a different genre or pull to refresh"
                                                }
                                                PcEmptyState(
                                                    icon = Icons.Rounded.Movie,
                                                    title = emptyTitle,
                                                    body = emptyBody,
                                                )
                                            }
                                        }
                                    }
                                }
                                else -> {
                                    val gridRows = items.chunked(gridColumns)
                                    items(
                                        items = gridRows,
                                        key = { row ->
                                            "disc_grid:" + row.joinToString(",") { "${it.mediaType}:${it.id}:${it.jellyfinItemId.orEmpty()}" }
                                        },
                                    ) { rowItems ->
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = PcDimens.ScreenPad),
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            for (item in rowItems) {
                                                WatchPosterGridCard(
                                                    item = item,
                                                    resolveImageUrl = viewModel::resolveImageUrl,
                                                    onClick = { openWatchItem(item) },
                                                    onPlay = if (item.status == SeerrStatus.AVAILABLE || !item.jellyfinItemId.isNullOrBlank()) {
                                                        {
                                                            tryPlayOnlineOrOffline(
                                                                item.jellyfinItemId,
                                                                item.id.takeIf { it > 0 },
                                                                item.mediaType,
                                                                null,
                                                                null,
                                                            )
                                                        }
                                                    } else {
                                                        null
                                                    },
                                                    modifier = Modifier.weight(1f),
                                                )
                                            }
                                            repeat(gridColumns - rowItems.size) {
                                                Spacer(modifier = Modifier.weight(1f))
                                            }
                                        }
                                    }

                                    if (state.hasMoreDiscover) {
                                        item(key = "load_more_discover") {
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = PcDimens.ScreenPad, vertical = 4.dp),
                                                contentAlignment = if (useDesktopBrowse) Alignment.Center else Alignment.CenterStart,
                                            ) {
                                                PcButton(
                                                    label = "Load more",
                                                    onClick = viewModel::loadMoreDiscover,
                                                    variant = PcButtonVariant.Subtle,
                                                    busy = state.loadingMoreDiscover,
                                                    modifier = if (useDesktopBrowse) {
                                                        Modifier.widthIn(min = 200.dp, max = 280.dp)
                                                    } else {
                                                        Modifier.fillMaxWidth()
                                                    },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        WatchTab.REQUESTS -> {
                            // Preserved full Requests experience: status filter chips + request rows (2-col on desktop)
                            item(key = "status_filters") {
                                val statusFilterState = rememberLazyListState()
                                LazyRow(
                                    state = statusFilterState,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .pcHorizontalWheelScroll(statusFilterState),
                                    contentPadding = PaddingValues(horizontal = PcDimens.ScreenPad),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    items(state.visibleFilterTabs, key = { it.wire }) { tab ->
                                        SeerrFilterChip(
                                            label = tab.label,
                                            count = state.counts?.get(tab.wire),
                                            selected = state.statusFilter == tab,
                                            onClick = { viewModel.selectStatusFilter(tab) },
                                        )
                                    }
                                }
                            }

                            item(key = "requests_header") {
                                val sectionTitle = if (state.statusFilter == SeerrRequestFilter.ALL) {
                                    "Requests"
                                } else {
                                    "${state.statusFilter.label} requests"
                                }
                                Box(modifier = Modifier.padding(horizontal = PcDimens.ScreenPad)) {
                                    PcSectionLabel(
                                        label = sectionTitle,
                                        trailing = {
                                            when {
                                                state.loadingFilter -> {
                                                    CircularProgressIndicator(
                                                        color = colors.accent,
                                                        strokeWidth = 2.dp,
                                                        modifier = Modifier.size(16.dp),
                                                    )
                                                }
                                                state.requests != null -> {
                                                    Text(
                                                        text = state.requests!!.size.toString(),
                                                        color = colors.textFaint,
                                                        style = type.caption.tabular(),
                                                    )
                                                }
                                            }
                                        },
                                    )
                                }
                            }

                            val requests = state.requests
                            when {
                                requests == null -> {
                                    items(3, key = { "skel_$it" }) {
                                        Box(modifier = Modifier.padding(horizontal = PcDimens.ScreenPad)) {
                                            SeerrRowSkeleton()
                                        }
                                    }
                                }
                                requests.isEmpty() -> {
                                    item(key = "empty_requests") {
                                        Box(modifier = Modifier.padding(horizontal = PcDimens.ScreenPad)) {
                                            PcCard(modifier = Modifier.fillMaxWidth()) {
                                                PcEmptyState(
                                                    icon = Icons.Rounded.Movie,
                                                    title = if (state.statusFilter == SeerrRequestFilter.ALL) {
                                                        "No requests yet"
                                                    } else {
                                                        "No ${state.statusFilter.label.lowercase()} requests"
                                                    },
                                                    body = "Tap Search above to request movies, TV shows, or collections",
                                                )
                                            }
                                        }
                                    }
                                }
                                else -> {
                                    if (useDesktopMultiColumn) {
                                        val requestRows = requests.chunked(2)
                                        items(
                                            items = requestRows,
                                            key = { row -> "req_row:" + row.joinToString(",") { it.id.toString() } },
                                        ) { rowItems ->
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = PcDimens.ScreenPad),
                                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                            ) {
                                                rowItems.forEach { req ->
                                                    Box(modifier = Modifier.weight(1f)) {
                                                        SeerrRequestRow(
                                                            request = req,
                                                            dimmed = state.loadingFilter,
                                                            onClick = {
                                                                openDetailAdaptive(
                                                                    req.mediaType,
                                                                    req.tmdbId,
                                                                    req.toSeedItem(),
                                                                )
                                                            },
                                                        )
                                                    }
                                                }
                                                if (rowItems.size == 1) Spacer(modifier = Modifier.weight(1f))
                                            }
                                        }
                                    } else {
                                        items(
                                            items = requests,
                                            key = { "req:${it.id}" },
                                        ) { req ->
                                            Box(modifier = Modifier.padding(horizontal = PcDimens.ScreenPad)) {
                                                SeerrRequestRow(
                                                    request = req,
                                                    dimmed = state.loadingFilter,
                                                    onClick = {
                                                        openDetailAdaptive(
                                                            req.mediaType,
                                                            req.tmdbId,
                                                            req.toSeedItem(),
                                                        )
                                                    },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        }
        }

        if (showDetailPane) {
            VerticalDivider(
                modifier = Modifier.fillMaxHeight(),
                thickness = 0.5.dp,
                color = colors.hairline,
            )
            Box(
                modifier = Modifier
                    .weight(0.46f)
                    .widthIn(min = 360.dp)
                    .fillMaxHeight(),
            ) {
                when (paneKind) {
                    "person" -> {
                        personDetailPane?.invoke(
                            panePersonId,
                            panePersonName,
                            panePersonProfile,
                            {
                                if (paneMediaId > 0) {
                                    paneKind = "media"
                                } else {
                                    paneKind = null
                                }
                            },
                            { nextType, nextId, nextSeed ->
                                paneMediaSeed = nextSeed
                                paneMediaType = nextType
                                paneMediaId = nextId
                                paneKind = "media"
                            },
                        )
                    }
                    "media" -> {
                        mediaDetailPane?.invoke(
                            paneMediaType,
                            paneMediaId,
                            paneMediaSeed,
                            { paneKind = null },
                            { nextType, nextId, nextSeed ->
                                paneMediaSeed = nextSeed
                                paneMediaType = nextType
                                paneMediaId = nextId
                                paneKind = "media"
                            },
                            { personId, name, profilePath ->
                                panePersonId = personId
                                panePersonName = name
                                panePersonProfile = profilePath
                                paneKind = "person"
                            },
                        )
                    }
                }
            }
        }
    }

    SeerrCollectionSheet(
        state = state.collectionSheet,
        onRequestMovie = viewModel::requestCollectionMovie,
        onRequestAllMissing = viewModel::requestAllMissingInCollection,
        onSelectMovie = { movie ->
            viewModel.closeCollection()
            openDetailAdaptive("movie", movie.id, movie)
        },
        onDismiss = viewModel::closeCollection,
    )

    WatchBoxSetSheet(
        state = state.boxSetSheet,
        resolveImageUrl = viewModel::resolveImageUrl,
        onSelectItem = { movie ->
            viewModel.closeLibraryBoxSet()
            openWatchItem(movie)
        },
        onDismiss = viewModel::closeLibraryBoxSet,
    )

    pendingDeleteItem?.let { del ->
        PcConfirmDialog(
            title = "Delete offline download?",
            message = "Remove \"${del.title}\" (${WatchOfflineHelpers.formatBytes(del.downloadedBytes)}) from this phone?",
            confirmLabel = "Delete",
            dismissLabel = "Cancel",
            confirmVariant = PcButtonVariant.Danger,
            onConfirm = {
                viewModel.deleteOfflineDownload(del.jellyfinItemId)
                pendingDeleteItem = null
            },
            onDismiss = { pendingDeleteItem = null },
        )
    }

    if (confirmDeleteAll) {
        PcConfirmDialog(
            title = "Delete all offline downloads?",
            message = "Remove all downloaded movies and episodes from this phone?",
            confirmLabel = "Delete all",
            dismissLabel = "Cancel",
            confirmVariant = PcButtonVariant.Danger,
            onConfirm = {
                viewModel.deleteAllOfflineDownloads()
                confirmDeleteAll = false
            },
            onDismiss = { confirmDeleteAll = false },
        )
    }
}

@Composable
private fun DesktopWatchInlineSearchBox(
    query: String,
    searching: Boolean,
    focusRequester: FocusRequester,
    maxWidth: androidx.compose.ui.unit.Dp,
    onFocusChange: (Boolean) -> Unit,
    onQueryChange: (String) -> Unit,
    onSearchSubmit: () -> Unit,
    onClear: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    var focused by remember { mutableStateOf(false) }
    val hoverSource = remember { MutableInteractionSource() }
    val hovered by hoverSource.collectIsHoveredAsState()
    val shape = RoundedCornerShape(10.dp)

    Row(
        modifier = Modifier
            .widthIn(min = 180.dp, max = maxWidth)
            .height(36.dp)
            .clip(shape)
            .background(colors.surface)
            .border(
                width = if (focused) 1.dp else 0.5.dp,
                color = when {
                    focused -> colors.accent
                    hovered -> colors.textFaint
                    else -> colors.hairline
                },
                shape = shape,
            )
            .hoverable(hoverSource)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Icon(
            imageVector = Icons.Rounded.Search,
            contentDescription = null,
            tint = if (focused) colors.accent else colors.textFaint,
            modifier = Modifier.size(16.dp),
        )
        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (query.isEmpty()) {
                Text(
                    text = "Search Watch…",
                    color = colors.textFaint,
                    style = type.caption,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                cursorBrush = SolidColor(colors.accent),
                textStyle = type.caption.copy(color = colors.text),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { onSearchSubmit() }),
                modifier = Modifier
                    .fillMaxWidth()
                    .pcTextCursor()
                    .focusRequester(focusRequester)
                    .onFocusChanged {
                        focused = it.isFocused
                        onFocusChange(it.isFocused)
                    },
            )
        }
        when {
            searching -> {
                CircularProgressIndicator(
                    color = colors.accent,
                    strokeWidth = 1.8.dp,
                    modifier = Modifier.size(14.dp),
                )
            }
            query.isNotEmpty() -> {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .pcHoverHighlight()
                        .pcPointerHand()
                        .clickable(onClick = onClear),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Clear search",
                        tint = colors.textDim,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
            !focused -> {
                Text(
                    text = "Ctrl+K",
                    color = colors.textFaint,
                    style = type.micro.tabular(),
                    modifier = Modifier
                        .clip(RoundedCornerShape(5.dp))
                        .background(colors.surfaceRaised)
                        .border(0.5.dp, colors.hairline, RoundedCornerShape(5.dp))
                        .padding(horizontal = 5.dp, vertical = 1.dp),
                )
            }
        }
    }
}

@Composable
private fun WatchHeroCarousel(
    items: List<WatchItem>,
    playingOnTvKey: String?,
    busyMovieId: Int?,
    projectorPrimaryEnabled: Boolean,
    activeTvName: String,
    heroHeightDp: Int = 430,
    desktopStyle: Boolean = false,
    resolveImageUrl: (String?) -> String?,
    findCompletedOffline: (jellyfinItemId: String?, tmdbId: Int, mediaType: String) -> OfflineWatchItem?,
    onPlayOnPhone: (WatchItem, OfflineWatchItem?) -> Unit,
    onPlayOnTv: (WatchItem, forcePicker: Boolean) -> Unit,
    onRequest: (WatchItem) -> Unit,
    onOpenDetail: (WatchItem) -> Unit,
) {
    if (items.isEmpty()) return

    val colors = LocalPcColors.current
    val context = LocalContext.current
    val reducedMotion = rememberReducedMotion()
    var currentIndex by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(items.size) {
        if (currentIndex !in items.indices) {
            currentIndex = 0
        }
    }
    val safeIndex = currentIndex.coerceIn(0, items.lastIndex)
    val currentItem = items[safeIndex]

    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    val heroWidthPx = remember(density, configuration.screenWidthDp) {
        with(density) { configuration.screenWidthDp.dp.roundToPx() }.coerceAtLeast(1)
    }
    val heroHeightPx = remember(density, heroHeightDp) {
        with(density) { heroHeightDp.dp.roundToPx() }.coerceAtLeast(1)
    }
    val logoMaxWidthPx = remember(density, desktopStyle) {
        with(density) { (if (desktopStyle) 320.dp else 260.dp).roundToPx() }.coerceAtLeast(1)
    }
    val logoMaxHeightPx = remember(density, desktopStyle) {
        with(density) { (if (desktopStyle) 110.dp else 96.dp).roundToPx() }.coerceAtLeast(1)
    }

    // Preload the next slide's backdrop & ClearLogo at target pixel dimensions so crossfade has zero pop-in
    LaunchedEffect(items, safeIndex, heroWidthPx, heroHeightPx) {
        if (items.size <= 1) return@LaunchedEffect
        val nextItem = items[(safeIndex + 1) % items.size]
        val nextArtUrl = resolveImageUrl(nextItem.backdrop ?: nextItem.poster)
        if (!nextArtUrl.isNullOrBlank()) {
            SingletonImageLoader.get(context).enqueue(
                ImageRequest.Builder(context)
                    .data(nextArtUrl)
                    .size(heroWidthPx, heroHeightPx)
                    .build(),
            )
        }
        val nextLogoUrl = resolveImageUrl(nextItem.logoUrl)
        if (!nextLogoUrl.isNullOrBlank()) {
            SingletonImageLoader.get(context).enqueue(
                ImageRequest.Builder(context)
                    .data(nextLogoUrl)
                    .size(logoMaxWidthPx, logoMaxHeightPx)
                    .build(),
            )
        }
    }

    var isUserInteracting by remember { mutableStateOf(false) }
    val heroHoverSource = remember { MutableInteractionSource() }
    val isHeroHovered by heroHoverSource.collectIsHoveredAsState()
    val pauseAutoAdvance = isUserInteracting || (desktopStyle && isHeroHovered)
    val progress = remember { Animatable(0f) }

    // State-driven 6s auto-advance with linear progress fill; pauses smoothly while dragging or hovered on desktop
    LaunchedEffect(items.size, safeIndex, pauseAutoAdvance) {
        if (items.size <= 1 || pauseAutoAdvance) {
            return@LaunchedEffect
        }
        progress.snapTo(0f)
        progress.animateTo(
            targetValue = 1f,
            animationSpec = tween(durationMillis = 6_000, easing = LinearEasing),
        )
        currentIndex = (safeIndex + 1) % items.size
    }

    val heroShape = if (desktopStyle) RoundedCornerShape(16.dp) else RoundedCornerShape(0.dp)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (desktopStyle) {
                    Modifier.padding(horizontal = PcDimens.ScreenPad)
                } else {
                    Modifier
                },
            )
            .height(heroHeightDp.dp)
            .clip(heroShape)
            .background(colors.bg)
            .then(
                if (desktopStyle) {
                    Modifier
                        .border(0.5.dp, colors.hairline, heroShape)
                        .hoverable(heroHoverSource)
                        .pcPointerHand()
                } else {
                    Modifier
                },
            )
            .pointerInput(items.size) {
                if (items.size <= 1) return@pointerInput
                val swipeThresholdPx = 48.dp.toPx()
                var totalDragX = 0f
                detectHorizontalDragGestures(
                    onDragStart = {
                        totalDragX = 0f
                        isUserInteracting = true
                    },
                    onDragCancel = {
                        totalDragX = 0f
                        isUserInteracting = false
                    },
                    onDragEnd = {
                        if (abs(totalDragX) > swipeThresholdPx) {
                            val base = currentIndex.coerceIn(0, items.lastIndex)
                            currentIndex = if (totalDragX < 0f) {
                                (base + 1) % items.size
                            } else {
                                (base - 1 + items.size) % items.size
                            }
                        }
                        totalDragX = 0f
                        isUserInteracting = false
                    },
                    onHorizontalDrag = { change, dragAmount ->
                        change.consume()
                        totalDragX += dragAmount
                    },
                )
            }
            .clickable { onOpenDetail(currentItem) },
    ) {
        // 1. Full-bleed Backdrop Artwork crossfade + subtle Ken Burns slow scale drift
        AnimatedContent(
            targetState = currentItem,
            contentKey = { "${it.mediaType}:${it.id}" },
            transitionSpec = {
                if (reducedMotion) {
                    EnterTransition.None togetherWith ExitTransition.None
                } else {
                    fadeIn(tween(620, easing = PcMotion.EaseOut)) togetherWith
                        fadeOut(tween(480, easing = PcMotion.EaseIn))
                }
            },
            label = "hero_backdrop",
            modifier = Modifier.fillMaxSize(),
        ) { slideItem ->
            val artUrl = resolveImageUrl(slideItem.backdrop ?: slideItem.poster)
            val slideKey = "${slideItem.mediaType}:${slideItem.id}"
            val kenBurnsScale = remember(slideKey) { Animatable(1f) }
            LaunchedEffect(slideKey, pauseAutoAdvance, reducedMotion) {
                if (reducedMotion) {
                    kenBurnsScale.snapTo(1f)
                    return@LaunchedEffect
                }
                if (pauseAutoAdvance) return@LaunchedEffect
                val remainingMs = SeerrHelpers.heroKenBurnsRemainingMs(
                    currentScale = kenBurnsScale.value,
                    reducedMotion = false,
                )
                if (remainingMs > 0) {
                    kenBurnsScale.animateTo(
                        targetValue = SeerrHelpers.HERO_KEN_BURNS_MAX_SCALE,
                        animationSpec = tween(durationMillis = remainingMs, easing = LinearEasing),
                    )
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(heroShape),
            ) {
                if (!artUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = artUrl,
                        contentDescription = slideItem.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                val s = if (reducedMotion) 1f else kenBurnsScale.value
                                scaleX = s
                                scaleY = s
                            },
                    )
                } else {
                    Icon(
                        imageVector = if (slideItem.isTv) Icons.Rounded.Tv else Icons.Rounded.Movie,
                        contentDescription = null,
                        tint = colors.textFaint,
                        modifier = Modifier
                            .size(48.dp)
                            .align(Alignment.Center),
                    )
                }
            }
        }

        // 2. Dark cinema scrims (vertical on phone; directional left-to-right + soft bottom on desktop)
        if (desktopStyle) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.horizontalGradient(
                            0.0f to colors.bg.copy(alpha = 0.90f),
                            0.36f to colors.bg.copy(alpha = 0.72f),
                            0.62f to colors.bg.copy(alpha = 0.22f),
                            1.0f to Color.Transparent,
                        ),
                    ),
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0.0f to colors.bg.copy(alpha = 0.30f),
                            0.24f to Color.Transparent,
                            0.68f to colors.bg.copy(alpha = 0.32f),
                            1.0f to colors.bg.copy(alpha = 0.88f),
                        ),
                    ),
            )
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0.0f to colors.bg.copy(alpha = 0.55f),
                            0.18f to Color.Transparent,
                            0.45f to colors.bg.copy(alpha = 0.22f),
                            0.74f to colors.bg.copy(alpha = 0.84f),
                            1.0f to colors.bg,
                        ),
                    ),
            )
        }

        // 3. Synchronized Foreground Text & Actions crossfade + subtle rise
        AnimatedContent(
            targetState = currentItem,
            contentKey = { "${it.mediaType}:${it.id}" },
            transitionSpec = {
                if (reducedMotion) {
                    EnterTransition.None togetherWith ExitTransition.None
                } else {
                    (fadeIn(tween(420, delayMillis = 80, easing = PcMotion.EaseOut)) +
                        slideInVertically(tween(420, delayMillis = 80, easing = PcMotion.EaseOut)) { 18 }) togetherWith
                        fadeOut(tween(200, easing = PcMotion.EaseIn))
                }
            },
            label = "hero_foreground",
            modifier = Modifier.fillMaxSize(),
        ) { slideItem ->
            val heroOffline = findCompletedOffline(slideItem.jellyfinItemId, slideItem.id, slideItem.mediaType)
            WatchHeroSlideForeground(
                item = slideItem,
                resolvedLogoUrl = resolveImageUrl(slideItem.logoUrl),
                offlineItem = heroOffline,
                projectorPrimaryEnabled = projectorPrimaryEnabled,
                activeTvName = activeTvName,
                busyPlayOnTv = playingOnTvKey == "hero:${slideItem.mediaType}:${slideItem.id}",
                busyRequest = busyMovieId == slideItem.id,
                hasMultipleSlides = items.size > 1,
                desktopStyle = desktopStyle,
                onPlayOnPhone = { onPlayOnPhone(slideItem, heroOffline) },
                onPlayOnTv = { forcePicker -> onPlayOnTv(slideItem, forcePicker) },
                onRequest = { onRequest(slideItem) },
                onOpenDetail = { onOpenDetail(slideItem) },
            )
        }

        // 3b. Desktop hover slide navigation arrows
        if (desktopStyle && items.size > 1) {
            AnimatedVisibility(
                visible = isHeroHovered,
                enter = fadeIn(tween(140)),
                exit = fadeOut(tween(140)),
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = 12.dp),
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(colors.surface.copy(alpha = 0.88f))
                        .border(0.5.dp, colors.hairline, CircleShape)
                        .pcHoverHighlight()
                        .pcPointerHand()
                        .clickable {
                            currentIndex = (safeIndex - 1 + items.size) % items.size
                        },
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowLeft,
                        contentDescription = "Previous slide",
                        tint = colors.text,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
            AnimatedVisibility(
                visible = isHeroHovered,
                enter = fadeIn(tween(140)),
                exit = fadeOut(tween(140)),
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 12.dp),
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(colors.surface.copy(alpha = 0.88f))
                        .border(0.5.dp, colors.hairline, CircleShape)
                        .pcHoverHighlight()
                        .pcPointerHand()
                        .clickable {
                            currentIndex = (safeIndex + 1) % items.size
                        },
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                        contentDescription = "Next slide",
                        tint = colors.text,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
        }

        // 4. Smoothly animated pagination progress pills
        if (items.size > 1) {
            Row(
                modifier = Modifier
                    .align(if (desktopStyle) Alignment.BottomEnd else Alignment.BottomCenter)
                    .padding(
                        end = if (desktopStyle) 22.dp else 0.dp,
                        bottom = if (desktopStyle) 16.dp else 10.dp,
                    ),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                items.indices.forEach { idx ->
                    val active = safeIndex == idx
                    val pillWidth by animateDpAsState(
                        targetValue = if (active) 28.dp else 5.dp,
                        animationSpec = PcMotion.fadeSpec(durationMillis = 260, reducedMotion = reducedMotion),
                        label = "hero_pill_width_$idx",
                    )
                    Box(
                        modifier = Modifier
                            .height(5.dp)
                            .width(pillWidth)
                            .clip(RoundedCornerShape(999.dp))
                            .background(Color.White.copy(alpha = if (active) 0.28f else 0.30f))
                            .pcPointerHand()
                            .clickable {
                                currentIndex = idx
                            },
                    ) {
                        if (active) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .drawBehind {
                                        val frac = progress.value.coerceIn(0f, 1f)
                                        val w = size.width * frac
                                        if (w > 0f) {
                                            val radius = size.height / 2f
                                            drawRoundRect(
                                                color = Color(0xFF3DDC97),
                                                size = Size(w, size.height),
                                                cornerRadius = CornerRadius(radius, radius),
                                            )
                                        }
                                    },
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun WatchHeroSlideForeground(
    item: WatchItem,
    resolvedLogoUrl: String?,
    offlineItem: OfflineWatchItem?,
    projectorPrimaryEnabled: Boolean,
    activeTvName: String,
    busyPlayOnTv: Boolean,
    busyRequest: Boolean,
    hasMultipleSlides: Boolean,
    desktopStyle: Boolean = false,
    onPlayOnPhone: () -> Unit,
    onPlayOnTv: (forcePicker: Boolean) -> Unit,
    onRequest: () -> Unit,
    onOpenDetail: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val badge = SeerrHelpers.statusBadge(item.status)
    val ratingStr = SeerrHelpers.formatVoteAverage(item.voteAverage)
    val isAvailable = item.status == SeerrStatus.AVAILABLE || item.status == SeerrStatus.PARTIAL
    val isDownloadedOffline = offlineItem != null
    val projectorPrimary = isAvailable && projectorPrimaryEnabled
    val canRequest = !isAvailable && (
        (item.isMovie && SeerrHelpers.isRequestableMovie(item.status)) || item.isTv
        )

    val effectiveResumeTicks = SeerrHelpers.effectiveResumeTicks(
        serverResumeTicks = item.positionTicks,
        serverPlayed = item.played,
        offlineItem = offlineItem,
    )
    val playLabel = SeerrHelpers.formatPlayButtonLabel(
        resumePositionTicks = effectiveResumeTicks,
        isOffline = isDownloadedOffline,
        episodeLabel = item.resumeEpisodeLabel,
    )

    val metaLine = buildList {
        item.year?.let { add(it.toString()) }
        ratingStr?.let { add("★ $it") }
        add(if (item.isTv) "TV Show" else "Movie")
    }.joinToString(" · ")

    Box(modifier = Modifier.fillMaxSize()) {
        // Top-left availability/media badge
        if (badge != null) {
            val (dotColor, _) = seerrToneColors(badge.tone)
            Row(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(
                        horizontal = if (desktopStyle) 28.dp else PcDimens.ScreenPad,
                        vertical = if (desktopStyle) 18.dp else 14.dp,
                    )
                    .clip(RoundedCornerShape(999.dp))
                    .background(colors.mediaChip)
                    .border(0.5.dp, colors.mediaChipBorder, RoundedCornerShape(999.dp))
                    .padding(horizontal = 9.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                Text(
                    text = if (isAvailable) "In Library" else badge.label,
                    color = colors.onMedia,
                    style = type.micro,
                )
            }
        }

        // Bottom content overlay (bounded left column on desktop; full-width on compact phone)
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .then(
                    if (desktopStyle) {
                        Modifier
                            .widthIn(max = 540.dp)
                            .padding(start = 28.dp, end = 28.dp, bottom = 24.dp)
                    } else {
                        Modifier
                            .fillMaxWidth()
                            .padding(
                                start = PcDimens.ScreenPad,
                                end = PcDimens.ScreenPad,
                                bottom = if (hasMultipleSlides) 28.dp else 18.dp,
                            )
                    },
                ),
            verticalArrangement = Arrangement.spacedBy(if (desktopStyle) 12.dp else 10.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(if (desktopStyle) 6.dp else 4.dp)) {
                WatchClearLogoTitle(
                    title = item.title,
                    logoUrl = resolvedLogoUrl,
                    fallbackStyle = TextStyle(
                        fontSize = if (desktopStyle) 30.sp else 26.sp,
                        fontWeight = FontWeight.SemiBold,
                        lineHeight = if (desktopStyle) 34.sp else 30.sp,
                        letterSpacing = (-0.4).sp,
                    ),
                    fallbackColor = colors.onMedia,
                    maxHeight = if (desktopStyle) 76.dp else 62.dp,
                    maxWidth = if (desktopStyle) 300.dp else 240.dp,
                    fallbackMaxLines = 2,
                )
                if (metaLine.isNotEmpty()) {
                    Text(
                        text = metaLine,
                        color = colors.onMediaDim,
                        style = type.caption.tabular().copy(fontWeight = FontWeight.Medium),
                        maxLines = 1,
                    )
                }
                if (item.overview.isNotBlank()) {
                    Text(
                        text = item.overview,
                        color = colors.onMediaDim,
                        fontSize = if (desktopStyle) 13.5.sp else 13.sp,
                        lineHeight = if (desktopStyle) 19.sp else 18.sp,
                        maxLines = if (desktopStyle) 3 else 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Row(
                modifier = if (desktopStyle) Modifier else Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val showPlayPrimary = isAvailable || isDownloadedOffline
                val showRequestPrimary = !showPlayPrimary && canRequest
                val primaryBtnMod = if (desktopStyle) Modifier else Modifier.weight(1f)

                when {
                    projectorPrimary -> {
                        WatchHeroPrimaryTvPlayButton(
                            label = SeerrHelpers.formatTvPlayButtonLabel(
                                resumePositionTicks = item.positionTicks,
                                deviceName = activeTvName,
                            ),
                            busy = busyPlayOnTv,
                            onClick = { onPlayOnTv(false) },
                            onOpenPicker = { onPlayOnTv(true) },
                            modifier = primaryBtnMod,
                        )
                    }
                    showPlayPrimary -> {
                        PcButton(
                            label = playLabel,
                            onClick = onPlayOnPhone,
                            variant = PcButtonVariant.Primary,
                            icon = Icons.Rounded.PlayArrow,
                            compact = true,
                            modifier = primaryBtnMod,
                        )
                    }
                    showRequestPrimary -> {
                        PcButton(
                            label = "Request",
                            onClick = onRequest,
                            variant = PcButtonVariant.Primary,
                            icon = Icons.Rounded.Add,
                            busy = busyRequest,
                            compact = true,
                            modifier = primaryBtnMod,
                        )
                    }
                    else -> {
                        PcButton(
                            label = "Details",
                            onClick = onOpenDetail,
                            variant = PcButtonVariant.Primary,
                            icon = Icons.Rounded.Info,
                            compact = true,
                            modifier = primaryBtnMod,
                        )
                    }
                }

                // Secondary Play locally button when primary Play targets the projector
                if (projectorPrimary) {
                    val phoneInteraction = remember { MutableInteractionSource() }
                    if (desktopStyle) {
                        Row(
                            modifier = Modifier
                                .height(38.dp)
                                .pcPressScale(interactionSource = phoneInteraction, pressedScale = 0.96f)
                                .clip(RoundedCornerShape(PcDimens.RadiusSm))
                                .background(colors.mediaChip)
                                .border(0.5.dp, colors.mediaChipBorder, RoundedCornerShape(PcDimens.RadiusSm))
                                .pcHoverHighlight()
                                .clickable(
                                    role = Role.Button,
                                    interactionSource = phoneInteraction,
                                    indication = ripple(),
                                    onClick = onPlayOnPhone,
                                )
                                .padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.PlayArrow,
                                contentDescription = null,
                                tint = colors.onMedia,
                                modifier = Modifier.size(17.dp),
                            )
                            Text(
                                text = "Play here",
                                color = colors.onMedia,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                            )
                        }
                    } else {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .pcPressScale(interactionSource = phoneInteraction, pressedScale = 0.93f)
                                .clip(RoundedCornerShape(PcDimens.RadiusSm))
                                .background(colors.mediaChip)
                                .border(0.5.dp, colors.mediaChipBorder, RoundedCornerShape(PcDimens.RadiusSm))
                                .pcHoverHighlight()
                                .clickable(
                                    role = Role.Button,
                                    interactionSource = phoneInteraction,
                                    indication = ripple(),
                                    onClick = onPlayOnPhone,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Smartphone,
                                contentDescription = "Play on phone",
                                tint = colors.onMedia,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }

                // Details button when primary button is Play or Request
                if (showPlayPrimary || showRequestPrimary) {
                    val infoInteraction = remember { MutableInteractionSource() }
                    if (desktopStyle) {
                        Row(
                            modifier = Modifier
                                .height(38.dp)
                                .pcPressScale(interactionSource = infoInteraction, pressedScale = 0.96f)
                                .clip(RoundedCornerShape(PcDimens.RadiusSm))
                                .background(colors.mediaChip)
                                .border(0.5.dp, colors.mediaChipBorder, RoundedCornerShape(PcDimens.RadiusSm))
                                .pcHoverHighlight()
                                .clickable(
                                    role = Role.Button,
                                    interactionSource = infoInteraction,
                                    indication = ripple(),
                                    onClick = onOpenDetail,
                                )
                                .padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Info,
                                contentDescription = null,
                                tint = colors.onMedia,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = "Details",
                                color = colors.onMedia,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                            )
                        }
                    } else {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .pcPressScale(interactionSource = infoInteraction, pressedScale = 0.93f)
                                .clip(RoundedCornerShape(PcDimens.RadiusSm))
                                .background(colors.mediaChip)
                                .border(0.5.dp, colors.mediaChipBorder, RoundedCornerShape(PcDimens.RadiusSm))
                                .pcHoverHighlight()
                                .clickable(
                                    role = Role.Button,
                                    interactionSource = infoInteraction,
                                    indication = ripple(),
                                    onClick = onOpenDetail,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Info,
                                contentDescription = "Info",
                                tint = colors.onMedia,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun WatchHeroPrimaryTvPlayButton(
    label: String,
    busy: Boolean,
    onClick: () -> Unit,
    onOpenPicker: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val isClickable = !busy
    val shape = RoundedCornerShape(PcDimens.RadiusSm)
    val interactionSource = remember { MutableInteractionSource() }

    Row(
        modifier = modifier
            .pcPressScale(
                interactionSource = interactionSource,
                pressedScale = 0.97f,
                enabled = isClickable,
            )
            .height(38.dp)
            .clip(shape)
            .background(colors.accent)
            .alpha(if (busy) 0.85f else 1f)
            .pcHoverHighlight(enabled = isClickable)
            .onSecondaryClick(enabled = isClickable) { onOpenPicker() }
            .combinedClickable(
                enabled = isClickable,
                role = Role.Button,
                interactionSource = interactionSource,
                indication = ripple(),
                onClick = onClick,
                onLongClick = onOpenPicker,
            )
            .padding(horizontal = PcDimens.Space3),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        if (busy) {
            CircularProgressIndicator(
                color = colors.onAccent,
                strokeWidth = 2.dp,
                modifier = Modifier.size(15.dp),
            )
        } else {
            Icon(
                imageVector = Icons.Rounded.Tv,
                contentDescription = null,
                tint = colors.onAccent,
                modifier = Modifier.size(16.dp),
            )
        }
        Text(
            text = label,
            color = colors.onAccent,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun WatchContinueCard(
    item: WatchContinueItem,
    resolveImageUrl: (String?) -> String?,
    tvConnected: Boolean,
    busyPlayOnTv: Boolean,
    cardWidthDp: Int = 214,
    onPlayOnPhone: () -> Unit,
    onOpenDetail: () -> Unit,
    onPlayOnTv: (forcePicker: Boolean) -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val windowInfo = LocalPcWindowInfo.current
    val reducedMotion = rememberReducedMotion()
    val artUrl = resolveImageUrl(item.backdrop ?: item.poster)
    val remaining = SeerrHelpers.formatRemainingMinutes(item.remainingMinutes)
    val subLine = buildList {
        if (!item.episodeLabel.isNullOrBlank()) add(item.episodeLabel)
        if (item.isNextUp && !item.episodeTitle.isNullOrBlank()) {
            add(item.episodeTitle)
        } else if (remaining != null) {
            add(remaining)
        } else if (!item.episodeTitle.isNullOrBlank()) {
            add(item.episodeTitle)
        }
    }.joinToString(" · ")
    val thumbInteraction = remember { MutableInteractionSource() }
    val castInteraction = remember { MutableInteractionSource() }
    val detailInteraction = remember { MutableInteractionSource() }
    val cardHoverSource = remember { MutableInteractionSource() }
    val cardHovered by cardHoverSource.collectIsHoveredAsState()
    val borderColor by animateColorAsState(
        targetValue = if (!windowInfo.isCompact && cardHovered) colors.textFaint.copy(alpha = 0.55f) else Color.Transparent,
        animationSpec = tween(120),
        label = "cwBorder",
    )
    var menuExpanded by remember { mutableStateOf(false) }
    var menuAnchor by remember { mutableStateOf(Offset.Zero) }

    Box(modifier = Modifier.width(cardWidthDp.dp)) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .pcPressScale(interactionSource = thumbInteraction, pressedScale = 0.975f)
                .pcPressScale(interactionSource = detailInteraction, pressedScale = 0.985f)
                .clip(RoundedCornerShape(12.dp))
                .background(colors.surface)
                .then(
                    if (!windowInfo.isCompact) {
                        Modifier
                            .border(0.5.dp, borderColor, RoundedCornerShape(12.dp))
                            .hoverable(cardHoverSource)
                            .onSecondaryClick { offset ->
                                menuAnchor = offset
                                menuExpanded = true
                            }
                    } else {
                        Modifier
                    },
                ),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .background(colors.surfaceRaised)
                    .pcPointerHand()
                    .clickable(
                        interactionSource = thumbInteraction,
                        indication = ripple(),
                        onClick = onPlayOnPhone,
                    ),
            ) {
            if (!artUrl.isNullOrBlank()) {
                AsyncImage(
                    model = artUrl,
                    contentDescription = item.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(
                    imageVector = if (item.isTv) Icons.Rounded.Tv else Icons.Rounded.Movie,
                    contentDescription = null,
                    tint = colors.textFaint,
                    modifier = Modifier
                        .size(28.dp)
                        .align(Alignment.Center),
                )
            }

            // Subtle dark scrim at bottom for progress bar contrast
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(44.dp)
                    .background(
                        Brush.verticalGradient(
                            0.0f to Color.Transparent,
                            1.0f to Color.Black.copy(alpha = 0.72f),
                        ),
                    ),
            )

            // Center Play button (plays directly on phone)
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.58f))
                    .border(0.75.dp, Color.White.copy(alpha = 0.28f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.PlayArrow,
                    contentDescription = "Play on phone",
                    tint = Color.White,
                    modifier = Modifier.size(24.dp),
                )
            }

            // Episode / Next Up pill
            val cornerBadge = when {
                item.isNextUp -> item.episodeLabel?.let { "Next · $it" } ?: "Next up"
                !item.episodeLabel.isNullOrBlank() -> item.episodeLabel
                else -> null
            }
            if (!cornerBadge.isNullOrBlank()) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(7.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(colors.mediaChip)
                        .border(0.5.dp, colors.mediaChipBorder, RoundedCornerShape(999.dp))
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = cornerBadge,
                        color = colors.onMedia,
                        style = type.micro.tabular(),
                        maxLines = 1,
                    )
                }
            }

            // Secondary Play on TV / Cast button (tap = smart cast, long-press / right-click = pick TV)
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(7.dp)
                    .size(28.dp)
                    .pcPressScale(
                        interactionSource = castInteraction,
                        pressedScale = 0.92f,
                        enabled = !busyPlayOnTv,
                    )
                    .clip(CircleShape)
                    .background(colors.mediaChip)
                    .border(0.5.dp, colors.mediaChipBorder, CircleShape)
                    .pcHoverHighlight(enabled = !busyPlayOnTv)
                    .onSecondaryClick(enabled = !busyPlayOnTv) { onPlayOnTv(true) }
                    .combinedClickable(
                        enabled = !busyPlayOnTv,
                        interactionSource = castInteraction,
                        indication = ripple(),
                        onClick = { onPlayOnTv(false) },
                        onLongClick = { onPlayOnTv(true) },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (busyPlayOnTv) {
                    CircularProgressIndicator(
                        color = colors.accent,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(13.dp),
                    )
                } else {
                    Icon(
                        imageVector = Icons.Rounded.Tv,
                        contentDescription = "Play on TV",
                        tint = if (tvConnected) colors.accent else colors.onMedia,
                        modifier = Modifier.size(15.dp),
                    )
                }
            }

            // Mint progress bar pinned to bottom of thumbnail
            if (item.progressPct > 0.0) {
                val targetFrac = (item.progressPct / 100.0).toFloat().coerceIn(0.03f, 1f)
                val animatedFrac by animateFloatAsState(
                    targetValue = targetFrac,
                    animationSpec = PcMotion.floatSpec(PcMotion.MeterDuration, reducedMotion),
                    label = "cwProgressFrac",
                )
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .height(3.dp)
                        .background(Color.White.copy(alpha = 0.22f)),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(animatedFrac)
                            .fillMaxHeight()
                            .background(colors.accent),
                    )
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .pcHoverHighlight()
                .clickable(
                    interactionSource = detailInteraction,
                    indication = ripple(),
                    onClick = onOpenDetail,
                )
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = item.title,
                color = colors.text,
                style = type.cardTitle.copy(fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subLine.isNotEmpty()) {
                Text(
                    text = subLine,
                    color = colors.textDim,
                    style = type.micro.tabular(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        }

        PcContextDropdownMenu(
            expanded = menuExpanded,
            onDismissRequest = { menuExpanded = false },
            anchorOffset = menuAnchor,
            headerTitle = item.title,
            headerSubtitle = subLine.takeIf { it.isNotBlank() },
        ) {
            PcContextMenuItem(
                label = "Resume here",
                icon = Icons.Rounded.PlayArrow,
                iconTint = colors.accent,
                onClick = {
                    menuExpanded = false
                    onPlayOnPhone()
                },
            )
            PcContextMenuItem(
                label = "Play on TV",
                icon = Icons.Rounded.Tv,
                onClick = {
                    menuExpanded = false
                    onPlayOnTv(false)
                },
            )
            PcContextMenuItem(
                label = "Choose TV device…",
                icon = Icons.Rounded.Tv,
                onClick = {
                    menuExpanded = false
                    onPlayOnTv(true)
                },
            )
            PcContextMenuItem(
                label = "Open details",
                icon = Icons.Rounded.Info,
                onClick = {
                    menuExpanded = false
                    onOpenDetail()
                },
            )
        }
    }
}

@Composable
private fun WatchOfflineActiveCard(
    item: OfflineWatchItem,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val isDownloading = item.status == OfflineDownloadStatus.DOWNLOADING
    val isQueued = item.status == OfflineDownloadStatus.QUEUED
    val isFailed = item.status == OfflineDownloadStatus.FAILED
    val barColor = if (isFailed) colors.bad else colors.accent
    val showRollingPct = (item.isTranscoding && item.progressPercent > 0) ||
        (!item.isTranscoding && item.totalBytes > 0L)
    val statusLine = if (item.isTranscoding) {
        val prof = item.profileBadgeLabel ?: "NVENC"
        if (item.progressPercent > 0) "Encoding $prof on PC" else "Encoding $prof on PC…"
    } else {
        val transport = item.activeTransport?.takeIf { it.isNotBlank() }
        val spd = WatchOfflineHelpers.formatSpeed(item.speedBytesPerSec)
        val sizePart = when {
            item.totalBytes > 0L ->
                "${WatchOfflineHelpers.formatBytes(item.downloadedBytes)} / ${WatchOfflineHelpers.formatBytes(item.totalBytes)}"
            item.downloadedBytes > 0L ->
                WatchOfflineHelpers.formatBytes(item.downloadedBytes)
            else -> null
        }
        buildList {
            when (item.status) {
                OfflineDownloadStatus.DOWNLOADING -> {
                    if (transport != null) {
                        add(transport)
                        item.profileBadgeLabel?.let { add(it) }
                        if (spd.isNotEmpty()) add(spd)
                        if (sizePart != null) {
                            add(sizePart)
                        } else if (spd.isEmpty()) {
                            add("Downloading")
                        }
                    } else {
                        add(item.profileBadgeLabel?.let { "Downloading $it" } ?: "Downloading")
                        if (spd.isNotEmpty()) add(spd)
                        if (sizePart != null) add(sizePart)
                    }
                }
                OfflineDownloadStatus.QUEUED -> {
                    add(item.profileBadgeLabel?.let { "Queued ($it)" } ?: "Queued")
                    if (transport != null) add(transport)
                    if (sizePart != null) add(sizePart)
                }
                OfflineDownloadStatus.PAUSED -> {
                    add("Paused")
                    if (sizePart != null) add(sizePart)
                }
                OfflineDownloadStatus.FAILED -> {
                    add(item.errorMessage ?: "Failed")
                    if (sizePart != null) add(sizePart)
                }
                OfflineDownloadStatus.COMPLETED -> {
                    add("Downloaded")
                    if (sizePart != null) add(sizePart)
                }
            }
        }.joinToString(" · ")
    }

    PcCard(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(14.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = item.title,
                        color = colors.text,
                        style = type.cardTitle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!item.subtitle.isNullOrBlank()) {
                        Text(
                            text = item.subtitle,
                            color = colors.textDim,
                            style = type.caption.tabular(),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = statusLine,
                        color = if (isFailed) colors.bad else colors.textFaint,
                        style = type.micro.tabular(),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (showRollingPct) {
                    RollingNumberText(
                        text = "${item.progressPercent}%",
                        color = if (isFailed) colors.bad else colors.accent,
                        style = type.caption.copy(fontWeight = FontWeight.SemiBold),
                        label = "offlineDlPct",
                    )
                }
            }

            PcProgressBar(
                progress = item.progressFraction,
                color = barColor,
                height = 4.dp,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (isDownloading || isQueued) {
                    PcButton(
                        label = "Pause",
                        onClick = onPause,
                        variant = PcButtonVariant.Subtle,
                        icon = Icons.Rounded.Pause,
                        compact = true,
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    PcButton(
                        label = "Resume",
                        onClick = onResume,
                        variant = PcButtonVariant.Primary,
                        icon = Icons.Rounded.PlayArrow,
                        compact = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                PcButton(
                    label = "Cancel",
                    onClick = onCancel,
                    variant = PcButtonVariant.Danger,
                    icon = Icons.Rounded.Close,
                    compact = true,
                )
            }
        }
    }
}

@Composable
private fun WatchOfflineCompletedCard(
    item: OfflineWatchItem,
    onPlay: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val localArt = item.localStillPath?.takeIf { File(it).isFile }
        ?: item.localPosterPath?.takeIf { File(it).isFile }
    val sizeText = WatchOfflineHelpers.formatBytes(item.downloadedBytes.coerceAtLeast(item.totalBytes))
    val metaLine = buildList {
        if (!item.subtitle.isNullOrBlank()) add(item.subtitle)
        item.profileBadgeLabel?.let { add(it) }
        add(sizeText)
        if (item.isWatched) add("Watched")
        if (item.subtitles.isNotEmpty()) {
            add("${item.subtitles.size} sub${if (item.subtitles.size == 1) "" else "s"}")
        }
    }.joinToString(" · ")

    PcCard(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(12.dp),
        onClick = onPlay,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .width(96.dp)
                    .aspectRatio(16f / 9f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(colors.surfaceRaised),
                contentAlignment = Alignment.Center,
            ) {
                if (localArt != null) {
                    AsyncImage(
                        model = File(localArt),
                        contentDescription = item.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Icon(
                        imageVector = if (item.mediaType == "episode") Icons.Rounded.Tv else Icons.Rounded.Movie,
                        contentDescription = null,
                        tint = colors.textFaint,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.6f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = "Play offline",
                        tint = Color.White,
                        modifier = Modifier.size(18.dp),
                    )
                }
                if (item.resumeProgressFraction > 0.02f) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .fillMaxWidth()
                            .height(3.dp)
                            .background(Color.White.copy(alpha = 0.25f)),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(item.resumeProgressFraction)
                                .fillMaxHeight()
                                .background(colors.accent),
                        )
                    }
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = item.title,
                    color = colors.text,
                    style = type.cardTitle.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = metaLine,
                    color = colors.textDim,
                    style = type.micro.tabular(),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            IconButton(onClick = onDelete) {
                Icon(
                    imageVector = Icons.Rounded.DeleteOutline,
                    contentDescription = "Delete offline download",
                    tint = colors.textDim,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

@Composable
private fun WatchDownloadRailCard(
    item: WatchDownloadItem,
    onClick: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val pct = item.percent.roundToInt().coerceIn(0, 100)
    val barColor = if (item.status == "warning") colors.warn else colors.accent
    val metaSuffix = buildList {
        if (!item.episodeLabel.isNullOrBlank()) add(item.episodeLabel)
        if (!item.eta.isNullOrBlank()) add(item.eta)
    }.joinToString(" · ")

    PcCard(
        modifier = Modifier.width(236.dp),
        contentPadding = PaddingValues(10.dp),
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SeerrPoster(
                url = item.poster,
                mediaType = item.mediaType,
                size = SeerrPosterSize.SM,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = item.title,
                    color = colors.text,
                    style = type.cardTitle.copy(fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Download,
                        contentDescription = null,
                        tint = barColor,
                        modifier = Modifier.size(13.dp),
                    )
                    RollingNumberText(
                        text = "$pct%",
                        color = barColor,
                        style = type.micro.copy(fontWeight = FontWeight.SemiBold),
                        label = "dlRailPct",
                    )
                    if (metaSuffix.isNotEmpty()) {
                        Text(
                            text = "· $metaSuffix",
                            color = colors.textDim,
                            style = type.micro.tabular(),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                PcProgressBar(
                    progress = (item.percent / 100.0).toFloat().coerceIn(0f, 1f),
                    color = barColor,
                    height = 3.dp,
                )
            }
        }
    }
}

@Composable
private fun WatchPosterRailCard(
    item: WatchItem,
    resolveImageUrl: (String?) -> String?,
    onClick: () -> Unit,
    cardWidthDp: Int = 108,
    inWatchlist: Boolean = false,
    onPlay: (() -> Unit)? = null,
    onToggleWatchlist: (() -> Unit)? = null,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val posterUrl = resolveImageUrl(item.poster)
    val subLine = buildList {
        item.year?.let { add(it.toString()) }
        SeerrHelpers.formatVoteAverage(item.voteAverage)?.let { add("★ $it") }
    }.joinToString(" · ")
    var menuExpanded by remember { mutableStateOf(false) }
    var menuAnchor by remember { mutableStateOf(Offset.Zero) }
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()

    Box(modifier = Modifier.width(cardWidthDp.dp)) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .pcPressScale(interactionSource = interactionSource, pressedScale = 0.965f)
                .clip(RoundedCornerShape(10.dp))
                .pcHoverHighlight(interactionSource = interactionSource)
                .onSecondaryClick { offset ->
                    menuAnchor = offset
                    menuExpanded = true
                }
                .clickable(
                    interactionSource = interactionSource,
                    indication = ripple(),
                    onClick = onClick,
                ),
        ) {
            WatchPosterBox(
                posterUrl = posterUrl,
                title = item.title,
                mediaType = item.mediaType,
                status = item.status,
                hovered = isHovered,
                onQuickPlay = onPlay,
            )
            Column(
                modifier = Modifier.padding(top = 6.dp, start = 2.dp, end = 2.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = item.title,
                    color = colors.text,
                    style = type.caption.copy(fontWeight = FontWeight.Medium, lineHeight = 16.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subLine.isNotEmpty()) {
                    Text(
                        text = subLine,
                        color = colors.textFaint,
                        style = type.micro.tabular(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        PcContextDropdownMenu(
            expanded = menuExpanded,
            onDismissRequest = { menuExpanded = false },
            anchorOffset = menuAnchor,
            headerTitle = item.title,
            headerSubtitle = subLine.takeIf { it.isNotBlank() },
        ) {
            PcContextMenuItem(
                label = "Open details",
                icon = Icons.Rounded.Info,
                onClick = {
                    menuExpanded = false
                    onClick()
                },
            )
            if (onPlay != null) {
                PcContextMenuItem(
                    label = "Play",
                    icon = Icons.Rounded.PlayArrow,
                    iconTint = colors.accent,
                    onClick = {
                        menuExpanded = false
                        onPlay()
                    },
                )
            }
            if (onToggleWatchlist != null) {
                PcContextMenuItem(
                    label = if (inWatchlist) "Remove from My List" else "Add to My List",
                    icon = if (inWatchlist) Icons.Rounded.Check else Icons.Rounded.Add,
                    onClick = {
                        menuExpanded = false
                        onToggleWatchlist()
                    },
                )
            }
        }
    }
}

@Composable
private fun WatchPosterGridCard(
    item: WatchItem,
    resolveImageUrl: (String?) -> String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    inWatchlist: Boolean = false,
    onPlay: (() -> Unit)? = null,
    onToggleWatchlist: (() -> Unit)? = null,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val posterUrl = resolveImageUrl(item.poster)
    val subLine = buildList {
        item.year?.let { add(it.toString()) }
        if (item.isTv) add("TV")
    }.joinToString(" · ")
    var menuExpanded by remember { mutableStateOf(false) }
    var menuAnchor by remember { mutableStateOf(Offset.Zero) }
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()

    Box(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .pcPressScale(interactionSource = interactionSource, pressedScale = 0.965f)
                .clip(RoundedCornerShape(10.dp))
                .pcHoverHighlight(interactionSource = interactionSource)
                .onSecondaryClick { offset ->
                    menuAnchor = offset
                    menuExpanded = true
                }
                .clickable(
                    interactionSource = interactionSource,
                    indication = ripple(),
                    onClick = onClick,
                ),
        ) {
            WatchPosterBox(
                posterUrl = posterUrl,
                title = item.title,
                mediaType = item.mediaType,
                status = item.status,
                hovered = isHovered,
                onQuickPlay = onPlay,
            )
            Column(
                modifier = Modifier.padding(top = 6.dp, start = 2.dp, end = 2.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = item.title,
                    color = colors.text,
                    style = type.caption.copy(fontWeight = FontWeight.Medium, lineHeight = 16.sp),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subLine.isNotEmpty()) {
                    Text(
                        text = subLine,
                        color = colors.textFaint,
                        style = type.micro.tabular(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        PcContextDropdownMenu(
            expanded = menuExpanded,
            onDismissRequest = { menuExpanded = false },
            anchorOffset = menuAnchor,
            headerTitle = item.title,
            headerSubtitle = subLine.takeIf { it.isNotBlank() },
        ) {
            PcContextMenuItem(
                label = "Open details",
                icon = Icons.Rounded.Info,
                onClick = {
                    menuExpanded = false
                    onClick()
                },
            )
            if (onPlay != null) {
                PcContextMenuItem(
                    label = "Play",
                    icon = Icons.Rounded.PlayArrow,
                    iconTint = colors.accent,
                    onClick = {
                        menuExpanded = false
                        onPlay()
                    },
                )
            }
            if (onToggleWatchlist != null) {
                PcContextMenuItem(
                    label = if (inWatchlist) "Remove from My List" else "Add to My List",
                    icon = if (inWatchlist) Icons.Rounded.Check else Icons.Rounded.Add,
                    onClick = {
                        menuExpanded = false
                        onToggleWatchlist()
                    },
                )
            }
        }
    }
}

@Composable
private fun WatchPosterBox(
    posterUrl: String?,
    title: String,
    mediaType: String,
    status: SeerrStatus,
    hovered: Boolean = false,
    onQuickPlay: (() -> Unit)? = null,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val windowInfo = LocalPcWindowInfo.current
    val badge = SeerrHelpers.statusBadge(status)
    val showDesktopHover = !windowInfo.isCompact && hovered
    val borderColor by animateColorAsState(
        targetValue = if (showDesktopHover) colors.textFaint.copy(alpha = 0.65f) else Color.Transparent,
        animationSpec = tween(120),
        label = "posterHoverBorder",
    )

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(2f / 3f)
            .clip(RoundedCornerShape(10.dp))
            .background(colors.surfaceRaised)
            .then(
                if (!windowInfo.isCompact) {
                    Modifier.border(0.75.dp, borderColor, RoundedCornerShape(10.dp))
                } else {
                    Modifier
                },
            ),
    ) {
        Icon(
            imageVector = if (mediaType == "tv") Icons.Rounded.Tv else Icons.Rounded.Movie,
            contentDescription = null,
            tint = colors.textFaint,
            modifier = Modifier
                .size(26.dp)
                .align(Alignment.Center),
        )
        if (!posterUrl.isNullOrBlank()) {
            AsyncImage(
                model = posterUrl,
                contentDescription = title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (onQuickPlay != null && !windowInfo.isCompact) {
            AnimatedVisibility(
                visible = hovered,
                enter = fadeIn(tween(130)),
                exit = fadeOut(tween(130)),
                modifier = Modifier.fillMaxSize(),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.34f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(colors.accent)
                            .pcPointerHand()
                            .clickable(onClick = onQuickPlay),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PlayArrow,
                            contentDescription = "Play $title",
                            tint = colors.onAccent,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
            }
        }
        if (badge != null) {
            val (fg, _) = seerrToneColors(badge.tone)
            val showCompactDot = status == SeerrStatus.AVAILABLE ||
                status == SeerrStatus.GRABBING ||
                status == SeerrStatus.REQUESTED ||
                status == SeerrStatus.PENDING ||
                status == SeerrStatus.PARTIAL
            if (showCompactDot) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .size(16.dp)
                        .clip(CircleShape)
                        .background(colors.mediaChip)
                        .border(0.5.dp, colors.mediaChipBorder, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(fg),
                    )
                }
            } else {
                Row(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(5.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(colors.mediaChip)
                        .border(0.5.dp, colors.mediaChipBorder, RoundedCornerShape(999.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(5.dp)
                            .clip(CircleShape)
                            .background(fg),
                    )
                    Text(
                        text = badge.label,
                        color = colors.onMedia,
                        style = type.micro.copy(fontSize = 11.sp),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun WatchRailSeeAllButton(
    label: String,
    onClick: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val interactionSource = remember { MutableInteractionSource() }
    Text(
        text = label,
        color = colors.accent,
        style = type.sectionLabel.copy(fontWeight = FontWeight.Medium),
        modifier = Modifier
            .pcPressScale(interactionSource = interactionSource, pressedScale = 0.95f)
            .clip(RoundedCornerShape(6.dp))
            .pcHoverHighlight(interactionSource = interactionSource)
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(),
                onClick = onClick,
            )
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

@Composable
private fun WatchHeroSkeleton(
    heightDp: Int = 310,
    desktopInset: Boolean = false,
) {
    val colors = LocalPcColors.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (desktopInset) Modifier.padding(horizontal = PcDimens.ScreenPad) else Modifier)
            .height(heightDp.dp)
            .clip(RoundedCornerShape(PcDimens.RadiusLg))
            .background(colors.surface),
    )
}

@Composable
private fun WatchRailSkeleton(columns: Int = 3) {
    val colors = LocalPcColors.current
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(
            modifier = Modifier
                .padding(horizontal = PcDimens.ScreenPad)
                .width(120.dp)
                .height(14.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(colors.surfaceRaised),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PcDimens.ScreenPad),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            repeat(columns.coerceAtLeast(3)) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .aspectRatio(2f / 3f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.surface),
                )
            }
        }
    }
}

@Composable
private fun WatchGridRowSkeleton(columns: Int = 3) {
    val colors = LocalPcColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = PcDimens.ScreenPad),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        repeat(columns.coerceAtLeast(1)) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .aspectRatio(2f / 3f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(colors.surface),
            )
        }
    }
}

@Composable
private fun SeerrSearchBar(
    query: String,
    searching: Boolean,
    focusRequester: FocusRequester,
    onQueryChange: (String) -> Unit,
    onSearchSubmit: () -> Unit,
    onClear: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(colors.surface)
            .border(0.5.dp, colors.hairline, RoundedCornerShape(12.dp))
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = Icons.Rounded.Search,
            contentDescription = null,
            tint = colors.textFaint,
            modifier = Modifier.size(20.dp),
        )
        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (query.isEmpty()) {
                Text(
                    text = "Search movies, TV, or collections",
                    color = colors.textFaint,
                    style = type.body,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                cursorBrush = SolidColor(colors.accent),
                textStyle = type.body.copy(color = colors.text),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { onSearchSubmit() }),
                modifier = Modifier
                    .fillMaxWidth()
                    .pcTextCursor()
                    .focusRequester(focusRequester),
            )
        }
        when {
            searching -> {
                CircularProgressIndicator(
                    color = colors.accent,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(18.dp),
                )
            }
            query.isNotEmpty() -> {
                IconButton(
                    onClick = onClear,
                    modifier = Modifier
                        .size(28.dp)
                        .pcPointerHand(),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Cancel,
                        contentDescription = "Clear search",
                        tint = colors.textFaint,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SeerrRecentSearchesSection(
    entries: List<String>,
    onSelect: (String) -> Unit,
    onRemove: (String) -> Unit,
    onClearAll: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "Recent searches",
                color = colors.textDim,
                style = type.sectionLabel,
            )
            Text(
                text = "Clear",
                color = colors.textDim,
                style = type.label,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .pcHoverHighlight()
                    .pcPointerHand()
                    .clickable(onClick = onClearAll)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(PcDimens.RadiusLg))
                .background(colors.surface),
        ) {
            entries.forEachIndexed { index, entry ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .pcHoverHighlight()
                        .pcPointerHand()
                        .clickable { onSelect(entry) }
                        .padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.History,
                        contentDescription = null,
                        tint = colors.textFaint,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = entry,
                        color = colors.text,
                        style = type.body,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(
                        onClick = { onRemove(entry) },
                        modifier = Modifier
                            .size(32.dp)
                            .pcPointerHand(),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Remove $entry",
                            tint = colors.textFaint,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                if (index < entries.lastIndex) {
                    HorizontalDivider(
                        thickness = 0.5.dp,
                        color = colors.hairline,
                        modifier = Modifier.padding(start = 44.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SeerrPosterGridCard(
    item: SeerrItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val badge = if (item.isCollection) null else SeerrHelpers.statusBadge(item.status)
    val fallbackIcon = when {
        item.isCollection -> Icons.Rounded.CollectionsBookmark
        item.isTv -> Icons.Rounded.Tv
        else -> Icons.Rounded.Movie
    }
    val subLine = buildList {
        item.year?.let { add(it.toString()) }
        if (item.isTv) add("TV")
    }.joinToString(" · ")
    val interactionSource = remember { MutableInteractionSource() }

    Column(
        modifier = modifier
            .pcPressScale(interactionSource = interactionSource, pressedScale = 0.965f)
            .clip(RoundedCornerShape(10.dp))
            .pcHoverHighlight()
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(),
                onClick = onClick,
            ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .clip(RoundedCornerShape(10.dp))
                .background(colors.surfaceRaised),
        ) {
            Icon(
                imageVector = fallbackIcon,
                contentDescription = null,
                tint = colors.textFaint,
                modifier = Modifier
                    .size(26.dp)
                    .align(Alignment.Center),
            )
            if (!item.poster.isNullOrBlank()) {
                AsyncImage(
                    model = item.poster,
                    contentDescription = item.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (item.isCollection) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(5.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(colors.surfaceRaised.copy(alpha = 0.92f))
                        .border(0.5.dp, colors.hairline, RoundedCornerShape(999.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = "Collection",
                        color = colors.textDim,
                        style = type.micro.copy(fontSize = 11.sp),
                        maxLines = 1,
                    )
                }
            } else if (badge != null) {
                val (fg, _) = seerrToneColors(badge.tone)
                Row(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(5.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(colors.mediaChip)
                        .border(0.5.dp, colors.mediaChipBorder, RoundedCornerShape(999.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(5.dp)
                            .clip(CircleShape)
                            .background(fg),
                    )
                    Text(
                        text = badge.label,
                        color = colors.onMedia,
                        style = type.micro.copy(fontSize = 11.sp),
                        maxLines = 1,
                    )
                }
            }
        }
        Column(
            modifier = Modifier.padding(top = 6.dp, start = 2.dp, end = 2.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = item.title,
                color = colors.text,
                style = type.caption.copy(fontWeight = FontWeight.Medium, lineHeight = 16.sp),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (subLine.isNotEmpty()) {
                Text(
                    text = subLine,
                    color = colors.textFaint,
                    style = type.micro.tabular(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun SeerrRequestRow(
    request: SeerrRequestItem,
    dimmed: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val seasonTag = SeerrHelpers.formatSeasonTag(request.mediaType, request.seasons)
    val age = SeerrHelpers.formatIsoAge(request.createdAt)
    val metaLine = buildList {
        add(seasonTag)
        request.year?.let { add(it.toString()) }
        if (request.requestedBy.isNotBlank()) add(request.requestedBy)
        if (age.isNotBlank()) add(age)
    }.joinToString(" · ")

    PcCard(
        modifier = Modifier.alpha(if (dimmed) 0.65f else 1f),
        contentPadding = PaddingValues(12.dp),
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SeerrPoster(
                url = request.poster,
                mediaType = request.mediaType,
                size = SeerrPosterSize.SM,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = request.title,
                    color = colors.text,
                    style = type.cardTitle.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = metaLine,
                    color = colors.textFaint,
                    style = type.caption.tabular(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            SeerrStatusPill(status = request.status)
        }
    }
}

private fun SeerrRequestItem.toSeedItem(): SeerrItem = SeerrItem(
    id = tmdbId,
    mediaType = mediaType,
    title = title,
    year = year,
    poster = poster,
    overview = "",
    status = status,
)

@Composable
private fun WatchSurpriseChip(
    loading: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        modifier = modifier
            .pcPressScale(
                interactionSource = interactionSource,
                pressedScale = 0.96f,
                enabled = !loading,
            )
            .height(34.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(colors.surface)
            .border(0.5.dp, colors.hairline, RoundedCornerShape(999.dp))
            .pcHoverHighlight(enabled = !loading, interactionSource = interactionSource)
            .clickable(
                enabled = !loading,
                interactionSource = interactionSource,
                indication = ripple(),
                onClick = onClick,
            )
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (loading) {
            CircularProgressIndicator(
                color = colors.accent,
                strokeWidth = 1.75.dp,
                modifier = Modifier.size(13.dp),
            )
        } else {
            Icon(
                imageVector = Icons.Rounded.Shuffle,
                contentDescription = null,
                tint = colors.accent,
                modifier = Modifier.size(15.dp),
            )
        }
        Text(
            text = "Surprise me",
            color = colors.text,
            style = type.caption.copy(fontWeight = FontWeight.Medium),
            maxLines = 1,
        )
    }
}

@Composable
private fun WatchBoxSetRailCard(
    boxSet: WatchBoxSet,
    resolveImageUrl: (String?) -> String?,
    onClick: () -> Unit,
    cardWidthDp: Int = 114,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val posterUrl = resolveImageUrl(boxSet.poster ?: boxSet.backdrop)
    val interactionSource = remember { MutableInteractionSource() }

    Column(
        modifier = modifier
            .width(cardWidthDp.dp)
            .pcPressScale(interactionSource = interactionSource, pressedScale = 0.965f)
            .clip(RoundedCornerShape(12.dp))
            .pcHoverHighlight(interactionSource = interactionSource)
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(),
                onClick = onClick,
            ),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .clip(RoundedCornerShape(12.dp))
                .background(colors.surfaceRaised),
        ) {
            Icon(
                imageVector = Icons.Rounded.CollectionsBookmark,
                contentDescription = null,
                tint = colors.textFaint,
                modifier = Modifier
                    .size(26.dp)
                    .align(Alignment.Center),
            )
            if (!posterUrl.isNullOrBlank()) {
                AsyncImage(
                    model = posterUrl,
                    contentDescription = boxSet.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (boxSet.itemCount > 0) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(colors.mediaChip)
                        .border(0.5.dp, colors.mediaChipBorder, RoundedCornerShape(999.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = boxSet.itemCount.toString(),
                        color = colors.onMedia,
                        style = type.micro.tabular(),
                    )
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = boxSet.name.ifBlank { "Collection" },
                color = colors.text,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (boxSet.itemCount > 0) {
                Text(
                    text = SeerrHelpers.boxSetCountLabel(boxSet.itemCount),
                    color = colors.textFaint,
                    style = type.micro.tabular(),
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun SmartDownloadsCard(
    enabled: Boolean,
    keepCount: Int,
    autoDeleteDays: Int,
    profile: String,
    onToggleEnabled: (Boolean) -> Unit,
    onSelectKeepCount: (Int) -> Unit,
    onSelectAutoDeleteDays: (Int) -> Unit,
    onSelectProfile: (String) -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val subtitle = if (autoDeleteDays > 0) {
        "Keep next $keepCount unwatched on Wi-Fi · auto-delete watched after ${autoDeleteDays}d"
    } else {
        "Keep next $keepCount unwatched episodes downloaded on Wi-Fi"
    }

    PcCard(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.AutoAwesome,
                    contentDescription = null,
                    tint = if (enabled) colors.accent else colors.textDim,
                    modifier = Modifier.size(20.dp),
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "Smart Downloads",
                        color = colors.text,
                        style = type.cardTitle,
                    )
                    Text(
                        text = subtitle,
                        color = colors.textDim,
                        style = type.caption.tabular(),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                PcSwitch(
                    checked = enabled,
                    onCheckedChange = onToggleEnabled,
                )
            }

            PcAnimatedVisibility(
                visible = enabled,
                label = "smartDownloadsOptions",
            ) {
                val reducedMotion = rememberReducedMotion()
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "Next episodes",
                            color = colors.textDim,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(1, 2, 3).forEach { n ->
                                val sel = keepCount == n
                                val chipInteraction = remember { MutableInteractionSource() }
                                val chipBg by animateColorAsState(
                                    targetValue = if (sel) colors.accentSoft else colors.surfaceRaised,
                                    animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                                    label = "smartDlKeepBg",
                                )
                                val chipFg by animateColorAsState(
                                    targetValue = if (sel) colors.accent else colors.textDim,
                                    animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                                    label = "smartDlKeepFg",
                                )
                                Box(
                                    modifier = Modifier
                                        .pcPressScale(interactionSource = chipInteraction, pressedScale = 0.95f)
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(chipBg)
                                        .clickable(
                                            interactionSource = chipInteraction,
                                            indication = ripple(),
                                        ) { onSelectKeepCount(n) }
                                        .padding(horizontal = 10.dp, vertical = 5.dp),
                                ) {
                                    Text(
                                        text = "$n",
                                        color = chipFg,
                                        style = type.caption.tabular(),
                                    )
                                }
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "Auto-delete watched",
                            color = colors.textDim,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(0 to "Off", 3 to "3d", 7 to "7d").forEach { (days, lbl) ->
                                val sel = autoDeleteDays == days
                                val chipInteraction = remember { MutableInteractionSource() }
                                val chipBg by animateColorAsState(
                                    targetValue = if (sel) colors.accentSoft else colors.surfaceRaised,
                                    animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                                    label = "smartDlAutoBg",
                                )
                                val chipFg by animateColorAsState(
                                    targetValue = if (sel) colors.accent else colors.textDim,
                                    animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                                    label = "smartDlAutoFg",
                                )
                                Box(
                                    modifier = Modifier
                                        .pcPressScale(interactionSource = chipInteraction, pressedScale = 0.95f)
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(chipBg)
                                        .clickable(
                                            interactionSource = chipInteraction,
                                            indication = ripple(),
                                        ) { onSelectAutoDeleteDays(days) }
                                        .padding(horizontal = 10.dp, vertical = 5.dp),
                                ) {
                                    Text(
                                        text = lbl,
                                        color = chipFg,
                                        style = type.caption.tabular(),
                                    )
                                }
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "Quality",
                            color = colors.textDim,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            WatchDownloadProfile.entries.forEach { prof ->
                                val sel = profile.equals(prof.wire, ignoreCase = true)
                                val shortLabel = when (prof) {
                                    WatchDownloadProfile.P1080 -> "1080p"
                                    WatchDownloadProfile.P720 -> "720p"
                                    WatchDownloadProfile.ORIGINAL -> "Original"
                                }
                                val chipInteraction = remember { MutableInteractionSource() }
                                val chipBg by animateColorAsState(
                                    targetValue = if (sel) colors.accentSoft else colors.surfaceRaised,
                                    animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                                    label = "smartDlProfBg",
                                )
                                val chipFg by animateColorAsState(
                                    targetValue = if (sel) colors.accent else colors.textDim,
                                    animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                                    label = "smartDlProfFg",
                                )
                                Box(
                                    modifier = Modifier
                                        .pcPressScale(interactionSource = chipInteraction, pressedScale = 0.95f)
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(chipBg)
                                        .clickable(
                                            interactionSource = chipInteraction,
                                            indication = ripple(),
                                        ) { onSelectProfile(prof.wire) }
                                        .padding(horizontal = 10.dp, vertical = 5.dp),
                                ) {
                                    Text(
                                        text = shortLabel,
                                        color = chipFg,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
