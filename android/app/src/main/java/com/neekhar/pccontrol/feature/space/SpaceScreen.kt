package com.neekhar.pccontrol.feature.space

import android.view.HapticFeedbackConstants
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import coil3.compose.AsyncImage
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.LocalPcWindowInfo
import com.neekhar.pccontrol.core.ui.PcBannerVisibility
import com.neekhar.pccontrol.core.ui.PcBottomSheet
import com.neekhar.pccontrol.core.ui.PcButton
import com.neekhar.pccontrol.core.ui.PcButtonVariant
import com.neekhar.pccontrol.core.ui.PcCard
import com.neekhar.pccontrol.core.ui.PcContentCrossfade
import com.neekhar.pccontrol.core.ui.PcContextDropdownMenu
import com.neekhar.pccontrol.core.ui.PcContextMenuItem
import com.neekhar.pccontrol.core.ui.PcEmptyState
import com.neekhar.pccontrol.core.ui.PcErrorBanner
import com.neekhar.pccontrol.core.ui.PcIconButton
import com.neekhar.pccontrol.core.ui.PcListCard
import com.neekhar.pccontrol.core.ui.PcMotion
import com.neekhar.pccontrol.core.ui.PcPill
import com.neekhar.pccontrol.core.ui.PcProgressBar
import com.neekhar.pccontrol.core.ui.PcScaffold
import com.neekhar.pccontrol.core.ui.PcSegmentOption
import com.neekhar.pccontrol.core.ui.PcSegmentedControl
import com.neekhar.pccontrol.core.ui.PcTone
import com.neekhar.pccontrol.core.ui.RollingNumberText
import com.neekhar.pccontrol.core.ui.onSecondaryClick
import com.neekhar.pccontrol.core.ui.pcDesktopSegmentedWidth
import com.neekhar.pccontrol.core.ui.pcHorizontalWheelScroll
import com.neekhar.pccontrol.core.ui.pcHoverHighlight
import com.neekhar.pccontrol.core.ui.pcPressScale
import com.neekhar.pccontrol.core.ui.rememberAdaptiveHorizontalPadding
import com.neekhar.pccontrol.core.ui.rememberReducedMotion
import kotlin.math.abs
import kotlinx.coroutines.flow.first

private sealed interface FocusedSpaceItem {
    data class Local(val item: SpaceCandidate) : FocusedSpaceItem
    data class Drive(val item: DriveItem) : FocusedSpaceItem
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SpaceScreen(
    viewModel: SpaceViewModel,
    onBack: (() -> Unit)? = null,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val colors = LocalPcColors.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val view = LocalView.current

    var searchOpen by remember { mutableStateOf(false) }
    var focusedItem by remember { mutableStateOf<FocusedSpaceItem?>(null) }

    LifecycleResumeEffect(viewModel) {
        viewModel.startStream()
        viewModel.onScreenResume()
        onPauseOrDispose { viewModel.stopStream() }
    }

    BackHandler(enabled = state.hasSelection) {
        viewModel.clearSelection()
    }

    val hdd = state.localData?.hdd
    val (statusText, statusTone) = remember(hdd, state.error) {
        when {
            !state.error.isNullOrBlank() -> "Offline" to PcTone.Bad
            hdd != null && !hdd.mounted -> "HDD not mounted" to PcTone.Warn
            hdd?.freeBytes != null && hdd.freeBytes < hdd.thresholdBytes -> "Low disk space" to PcTone.Warn
            else -> null to PcTone.Faint
        }
    }

    val tabOptions = remember {
        listOf(
            PcSegmentOption(id = SpaceTab.MOVIES, label = SpaceTab.MOVIES.label),
            PcSegmentOption(id = SpaceTab.TV_SHOWS, label = SpaceTab.TV_SHOWS.label),
            PcSegmentOption(id = SpaceTab.OFFLOADED, label = SpaceTab.OFFLOADED.label),
        )
    }

    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val windowInfo = LocalPcWindowInfo.current
    val isDesktopSpace = windowInfo.isDesktopLayout
    val showSearchField = searchOpen || state.query.isNotEmpty()
    val selectionMode = state.hasSelection
    val listState = rememberLazyListState()
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val searchFocusRequester = remember { FocusRequester() }
    var wasSearchFieldShown by remember { mutableStateOf(showSearchField) }
    val sidePad = rememberAdaptiveHorizontalPadding(
        maxWidth = if (isDesktopSpace) 1160.dp else 960.dp,
        wideContent = isDesktopSpace,
    )
    val reducedMotion = rememberReducedMotion()
    val hPad = Modifier.padding(horizontal = sidePad)
    val sectionPad = Modifier.padding(start = sidePad, end = sidePad, bottom = 12.dp)

    val visibleLocal = remember(state.allCandidates, state.tab, state.localStatusChip, state.sort, state.query) {
        if (state.tab == SpaceTab.OFFLOADED) emptyList() else state.visibleLocal
    }
    val visibleDrive = remember(state.allDriveItems, state.tab, state.driveKindFilter, state.sort, state.query) {
        if (state.tab == SpaceTab.OFFLOADED) state.visibleDrive else emptyList()
    }
    val filteredHighlightBytes = remember(
        state.tab,
        state.localSelection.totalBytes,
        state.localStatusChip,
        state.query,
        visibleLocal,
    ) {
        when {
            state.tab == SpaceTab.OFFLOADED -> 0L
            state.localSelection.totalBytes > 0L -> state.localSelection.totalBytes
            state.localStatusChip != LocalStatusChip.ALL || state.query.isNotBlank() ->
                visibleLocal.sumOf { it.sizeBytes }
            else -> 0L
        }
    }

    // Indices 0..7 are stable banner/summary wrappers above search_bar (index 8)
    val searchBarIndex = 8

    LaunchedEffect(showSearchField, isDesktopSpace) {
        if (isDesktopSpace) {
            wasSearchFieldShown = showSearchField
            return@LaunchedEffect
        }
        if (showSearchField && !wasSearchFieldShown) {
            wasSearchFieldShown = true
            withFrameNanos { }
            listState.animateScrollToItem(searchBarIndex)
            snapshotFlow {
                listState.layoutInfo.visibleItemsInfo.any { it.key == "search_bar" }
            }.first { it }
            withFrameNanos { }
            runCatching { searchFocusRequester.requestFocus() }
            keyboard?.show()
        } else if (!showSearchField && wasSearchFieldShown) {
            wasSearchFieldShown = false
            focusManager.clearFocus()
            keyboard?.hide()
        }
    }

    PcScaffold(
        modifier = if (!windowInfo.isCompact) {
            Modifier.onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when {
                    event.key == Key.Escape -> {
                        when {
                            state.hasSelection -> {
                                viewModel.clearSelection()
                                true
                            }
                            state.query.isNotEmpty() || searchOpen -> {
                                focusManager.clearFocus()
                                viewModel.updateQuery("")
                                searchOpen = false
                                true
                            }
                            else -> false
                        }
                    }
                    event.isCtrlPressed && event.key == Key.K -> {
                        searchOpen = true
                        runCatching { searchFocusRequester.requestFocus() }
                        true
                    }
                    else -> false
                }
            }
        } else {
            Modifier
        },
        title = "Space",
        statusText = statusText,
        statusTone = statusTone,
        showStatusDot = statusText != null,
        onBack = onBack,
        listState = listState,
        applyNavigationBarPadding = false,
        actions = {
            if (!isDesktopSpace) {
                PcIconButton(
                    icon = if (showSearchField) Icons.Rounded.Close else Icons.Rounded.Search,
                    contentDescription = if (showSearchField) "Close search" else "Search media",
                    tint = if (showSearchField) colors.text else colors.textDim,
                    onClick = {
                        if (showSearchField) {
                            focusManager.clearFocus()
                            keyboard?.hide()
                            viewModel.updateQuery("")
                            searchOpen = false
                        } else {
                            searchOpen = true
                        }
                    },
                )
            }
        },
    ) { innerPadding ->
        val topPad = innerPadding.calculateTopPadding()
        val pullState = rememberPullToRefreshState()
        Box(modifier = Modifier.fillMaxSize()) {
            PullToRefreshBox(
                isRefreshing = state.isRefreshing,
                onRefresh = viewModel::refresh,
                state = pullState,
                indicator = {
                    PullToRefreshDefaults.Indicator(
                        state = pullState,
                        isRefreshing = state.isRefreshing,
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
                        bottom = (if (selectionMode) 148.dp else 32.dp) + navBottom,
                    ),
                    verticalArrangement = Arrangement.spacedBy(0.dp),
                ) {
                    item(key = "err_local") {
                        var lastErr by remember { mutableStateOf(state.error) }
                        if (state.error != null) lastErr = state.error
                        PcBannerVisibility(visible = state.error != null, label = "spaceErrLocal") {
                            lastErr?.let { err ->
                                PcErrorBanner(
                                    title = err,
                                    tone = PcTone.Bad,
                                    modifier = sectionPad,
                                )
                            }
                        }
                    }

                    item(key = "err_drive") {
                        var lastDriveErr by remember { mutableStateOf(state.driveError) }
                        if (state.driveError != null) lastDriveErr = state.driveError
                        PcBannerVisibility(visible = state.driveError != null, label = "spaceErrDrive") {
                            lastDriveErr?.let { driveErr ->
                                PcErrorBanner(
                                    title = "Drive status unavailable",
                                    message = driveErr,
                                    tone = PcTone.Warn,
                                    modifier = sectionPad,
                                )
                            }
                        }
                    }

                    item(key = "notice") {
                        var lastNotice by remember { mutableStateOf(state.notice) }
                        if (state.notice != null) lastNotice = state.notice
                        PcBannerVisibility(visible = state.notice != null, label = "spaceNotice") {
                            lastNotice?.let { notice ->
                                PcErrorBanner(
                                    title = notice.title,
                                    message = notice.body,
                                    tone = when (notice.tone) {
                                        SpaceNoticeTone.OK -> PcTone.Ok
                                        SpaceNoticeTone.WARN -> PcTone.Warn
                                        SpaceNoticeTone.BAD -> PcTone.Bad
                                    },
                                    actionLabel = "Dismiss",
                                    onAction = viewModel::dismissNotice,
                                    modifier = sectionPad,
                                )
                            }
                        }
                    }

                    item(key = "free_feedback") {
                        var lastFb by remember { mutableStateOf(state.freeFeedback) }
                        if (state.freeFeedback != null) lastFb = state.freeFeedback
                        PcBannerVisibility(visible = state.freeFeedback != null, label = "spaceFreeFeedback") {
                            lastFb?.let { fb ->
                                Box(modifier = sectionPad) {
                                    FreeFeedbackCard(
                                        feedback = fb,
                                        onDismiss = viewModel::dismissFreeFeedback,
                                    )
                                }
                            }
                        }
                    }

                    item(key = "drive_delete_feedback") {
                        var lastFb by remember { mutableStateOf(state.driveDeleteFeedback) }
                        if (state.driveDeleteFeedback != null) lastFb = state.driveDeleteFeedback
                        PcBannerVisibility(visible = state.driveDeleteFeedback != null, label = "spaceDriveDeleteFeedback") {
                            lastFb?.let { fb ->
                                Box(modifier = sectionPad) {
                                    DriveDeleteFeedbackCard(
                                        feedback = fb,
                                        onDismiss = viewModel::dismissDriveDeleteFeedback,
                                    )
                                }
                            }
                        }
                    }

                    // ONE unified Disk + Google Drive storage summary card (soft 180ms skeleton crossfade)
                    item(key = "storage_summary") {
                        Box(modifier = sectionPad) {
                            PcContentCrossfade(
                                targetState = hdd != null,
                                durationMillis = PcMotion.CrossfadeSkeleton,
                                label = "spaceStorageCrossfade",
                            ) { hasHdd ->
                                if (hasHdd && hdd != null) {
                                    UnifiedStorageCard(
                                        hdd = hdd,
                                        drive = state.driveData,
                                        highlightBytes = filteredHighlightBytes,
                                    )
                                } else {
                                    StorageSummarySkeleton()
                                }
                            }
                        }
                    }

                    item(key = "active_transfers") {
                        var lastJobs by remember { mutableStateOf(state.activeJobs) }
                        if (state.activeJobs.isNotEmpty()) lastJobs = state.activeJobs
                        PcBannerVisibility(visible = state.activeJobs.isNotEmpty(), label = "spaceActiveTransfers") {
                            if (lastJobs.isNotEmpty()) {
                                Box(modifier = sectionPad) {
                                    ActiveTransfersCard(
                                        jobs = lastJobs,
                                        cancellingJobId = state.cancellingJobId,
                                        onCancel = viewModel::cancelJob,
                                    )
                                }
                            }
                        }
                    }

                    item(key = "upstream_err") {
                        var lastMsg by remember { mutableStateOf(state.upstreamErrorBanner) }
                        if (state.upstreamErrorBanner != null) lastMsg = state.upstreamErrorBanner
                        PcBannerVisibility(visible = state.upstreamErrorBanner != null, label = "spaceUpstreamErr") {
                            lastMsg?.let { msg ->
                                PcErrorBanner(
                                    title = msg,
                                    tone = PcTone.Warn,
                                    modifier = sectionPad,
                                )
                            }
                        }
                    }

                    // Collapsible search field on mobile/medium (desktop shows inline search beside tabs)
                    item(key = "search_bar") {
                        androidx.compose.animation.AnimatedVisibility(
                            visible = !isDesktopSpace && showSearchField,
                            enter = expandVertically() + fadeIn(),
                            exit = shrinkVertically() + fadeOut(),
                        ) {
                            Box(modifier = sectionPad) {
                                SpaceSearchField(
                                    query = state.query,
                                    placeholder = when (state.tab) {
                                        SpaceTab.MOVIES -> "Search local movies"
                                        SpaceTab.TV_SHOWS -> "Search TV seasons"
                                        SpaceTab.OFFLOADED -> "Search offloaded media"
                                    },
                                    focusRequester = searchFocusRequester,
                                    onQueryChange = viewModel::updateQuery,
                                    onSearchSubmit = {
                                        focusManager.clearFocus()
                                        keyboard?.hide()
                                    },
                                )
                            }
                        }
                    }

                    // Compact tabs + filter chips + labeled count & sort bar (flush aligned via sidePad)
                    item(key = "controls") {
                        Column(
                            modifier = Modifier.padding(bottom = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            if (isDesktopSpace) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = sidePad),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    PcSegmentedControl(
                                        options = tabOptions,
                                        selected = state.tab,
                                        onSelect = viewModel::selectTab,
                                        modifier = Modifier.pcDesktopSegmentedWidth(380.dp),
                                    )
                                    Spacer(modifier = Modifier.weight(1f))
                                    Box(modifier = Modifier.widthIn(min = 220.dp, max = 340.dp)) {
                                        SpaceSearchField(
                                            query = state.query,
                                            placeholder = when (state.tab) {
                                                SpaceTab.MOVIES -> "Filter movies (Ctrl+K)"
                                                SpaceTab.TV_SHOWS -> "Filter TV seasons (Ctrl+K)"
                                                SpaceTab.OFFLOADED -> "Filter offloaded (Ctrl+K)"
                                            },
                                            focusRequester = searchFocusRequester,
                                            onQueryChange = viewModel::updateQuery,
                                            onSearchSubmit = {
                                                focusManager.clearFocus()
                                                keyboard?.hide()
                                            },
                                        )
                                    }
                                }
                            } else {
                                PcSegmentedControl(
                                    options = tabOptions,
                                    selected = state.tab,
                                    onSelect = viewModel::selectTab,
                                    modifier = hPad,
                                )
                            }
                            FilterAndSortBar(
                                tab = state.tab,
                                localStatusChip = state.localStatusChip,
                                driveKindFilter = state.driveKindFilter,
                                sort = state.sort,
                                visibleCount = if (state.tab == SpaceTab.OFFLOADED) {
                                    visibleDrive.size
                                } else {
                                    visibleLocal.size
                                },
                                horizontalPadding = sidePad,
                                onSelectLocalChip = viewModel::selectLocalStatusChip,
                                onSelectDriveFilter = viewModel::selectDriveKindFilter,
                                onSelectSort = viewModel::selectSort,
                            )
                        }
                    }

                    if (state.tab == SpaceTab.OFFLOADED) {
                        val drive = state.driveData
                        when {
                            drive == null -> {
                                item(key = "drive_skel") {
                                    Box(
                                        modifier = Modifier
                                            .animateItem(
                                                fadeInSpec = PcMotion.fadeSpec(PcMotion.CrossfadeSkeleton, reducedMotion),
                                                placementSpec = PcMotion.gentleSpec(reducedMotion),
                                                fadeOutSpec = PcMotion.fadeSpec(PcMotion.CrossfadeSkeleton, reducedMotion),
                                            )
                                            .then(hPad),
                                    ) { MediaListSkeleton() }
                                }
                            }
                            !drive.configured -> {
                                item(key = "drive_unconfigured") {
                                    Box(
                                        modifier = Modifier
                                            .animateItem(
                                                fadeInSpec = PcMotion.fadeSpec(PcMotion.CrossfadeSkeleton, reducedMotion),
                                                placementSpec = PcMotion.gentleSpec(reducedMotion),
                                                fadeOutSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                                            )
                                            .then(hPad),
                                    ) {
                                        PcCard {
                                            PcEmptyState(
                                                icon = Icons.Rounded.CloudOff,
                                                title = "Drive not configured",
                                                body = "Add a 'gdrive' remote in rclone on your PC to offload and stream media.",
                                            )
                                        }
                                    }
                                }
                            }
                            visibleDrive.isEmpty() -> {
                                item(key = "drive_empty") {
                                    Box(
                                        modifier = Modifier
                                            .animateItem(
                                                fadeInSpec = PcMotion.fadeSpec(PcMotion.CrossfadeSkeleton, reducedMotion),
                                                placementSpec = PcMotion.gentleSpec(reducedMotion),
                                                fadeOutSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                                            )
                                            .then(hPad),
                                    ) {
                                        PcCard {
                                            PcEmptyState(
                                                icon = Icons.Rounded.CloudDone,
                                                title = if (state.query.isNotBlank()) {
                                                    "No matching offloaded items"
                                                } else {
                                                    when (state.driveKindFilter) {
                                                        SpaceFilter.MOVIE -> "No offloaded movies"
                                                        SpaceFilter.SEASON -> "No offloaded TV seasons"
                                                        SpaceFilter.ALL -> "Nothing on Drive yet"
                                                    }
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                            else -> {
                                val items = visibleDrive
                                val selectedPaths = state.effectiveSelectedDrivePaths
                                val activeMap = state.activeDriveJobs
                                itemsIndexed(
                                    items = items,
                                    key = { _, item -> "drive_${item.relPath}" },
                                ) { index, item ->
                                    if (state.posterUrlFor(item) == null) {
                                        LaunchedEffect(viewModel, lifecycle, item.posterCacheKey) {
                                            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                                                viewModel.resolvePoster(item.kind, item.title, item.year, item.tmdbId)
                                            }
                                        }
                                    }
                                    val rowShape = RoundedCornerShape(
                                        topStart = if (index == 0) 16.dp else 0.dp,
                                        topEnd = if (index == 0) 16.dp else 0.dp,
                                        bottomStart = if (index == items.lastIndex) 16.dp else 0.dp,
                                        bottomEnd = if (index == items.lastIndex) 16.dp else 0.dp,
                                    )
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .animateItem(
                                                fadeInSpec = PcMotion.fadeSpec(PcMotion.CrossfadeSkeleton, reducedMotion),
                                                placementSpec = PcMotion.gentleSpec(reducedMotion),
                                                fadeOutSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                                            )
                                            .padding(horizontal = sidePad)
                                            .clip(rowShape)
                                            .background(colors.surface),
                                    ) {
                                        DriveItemRow(
                                            item = item,
                                            posterUrl = state.posterUrlFor(item),
                                            selectionMode = selectionMode,
                                            selected = item.relPath in selectedPaths,
                                            activeJob = activeMap[item.relPath],
                                            showDivider = index < items.lastIndex,
                                            onClick = {
                                                if (selectionMode) {
                                                    viewModel.toggleDriveItem(item.relPath)
                                                } else {
                                                    focusedItem = FocusedSpaceItem.Drive(item)
                                                }
                                            },
                                            onLongClick = {
                                                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                                viewModel.toggleDriveItem(item.relPath)
                                            },
                                            onQuickRestore = { viewModel.restoreDriveItemImmediately(item) },
                                            onQuickDelete = { viewModel.selectOnlyDriveAndConfirm(item.relPath, SpaceConfirmAction.DELETE_DRIVE) },
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        when {
                            state.localData == null -> {
                                item(key = "local_skel") {
                                    Box(
                                        modifier = Modifier
                                            .animateItem(
                                                fadeInSpec = PcMotion.fadeSpec(PcMotion.CrossfadeSkeleton, reducedMotion),
                                                placementSpec = PcMotion.gentleSpec(reducedMotion),
                                                fadeOutSpec = PcMotion.fadeSpec(PcMotion.CrossfadeSkeleton, reducedMotion),
                                            )
                                            .then(hPad),
                                    ) { MediaListSkeleton() }
                                }
                            }
                            visibleLocal.isEmpty() -> {
                                item(key = "local_empty") {
                                    Box(
                                        modifier = Modifier
                                            .animateItem(
                                                fadeInSpec = PcMotion.fadeSpec(PcMotion.CrossfadeSkeleton, reducedMotion),
                                                placementSpec = PcMotion.gentleSpec(reducedMotion),
                                                fadeOutSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                                            )
                                            .then(hPad),
                                    ) {
                                        PcCard {
                                            PcEmptyState(
                                                icon = Icons.Rounded.Storage,
                                                title = if (state.query.isNotBlank()) {
                                                    "No matching media"
                                                } else if (state.tab == SpaceTab.MOVIES) {
                                                    when (state.localStatusChip) {
                                                        LocalStatusChip.WATCHED -> "No watched movies"
                                                        LocalStatusChip.UNWATCHED -> "No unwatched movies"
                                                        LocalStatusChip.ALL -> "No local movies found"
                                                    }
                                                } else {
                                                    when (state.localStatusChip) {
                                                        LocalStatusChip.WATCHED -> "No watched TV seasons"
                                                        LocalStatusChip.UNWATCHED -> "No unwatched TV seasons"
                                                        LocalStatusChip.ALL -> "No local TV seasons found"
                                                    }
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                            else -> {
                                val items = visibleLocal
                                val selectedIds = state.effectiveSelectedLocalIds
                                val activeMap = state.activeLocalJobs
                                itemsIndexed(
                                    items = items,
                                    key = { _, item -> "local_${item.id}" },
                                ) { index, item ->
                                    if (state.posterUrlFor(item) == null) {
                                        LaunchedEffect(viewModel, lifecycle, item.posterCacheKey) {
                                            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                                                viewModel.resolvePoster(item.kind, item.title, item.year, item.tmdbId)
                                            }
                                        }
                                    }
                                    val rowShape = RoundedCornerShape(
                                        topStart = if (index == 0) 16.dp else 0.dp,
                                        topEnd = if (index == 0) 16.dp else 0.dp,
                                        bottomStart = if (index == items.lastIndex) 16.dp else 0.dp,
                                        bottomEnd = if (index == items.lastIndex) 16.dp else 0.dp,
                                    )
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .animateItem(
                                                fadeInSpec = PcMotion.fadeSpec(PcMotion.CrossfadeSkeleton, reducedMotion),
                                                placementSpec = PcMotion.gentleSpec(reducedMotion),
                                                fadeOutSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                                            )
                                            .padding(horizontal = sidePad)
                                            .clip(rowShape)
                                            .background(colors.surface),
                                    ) {
                                        CandidateRow(
                                            item = item,
                                            posterUrl = state.posterUrlFor(item),
                                            selectionMode = selectionMode,
                                            selected = item.id in selectedIds,
                                            activeJob = activeMap[item.id],
                                            showDivider = index < items.lastIndex,
                                            offloadDisabled = state.driveExplicitlyUnconfigured,
                                            onClick = {
                                                if (selectionMode) {
                                                    viewModel.toggleLocalItem(item.id)
                                                } else {
                                                    focusedItem = FocusedSpaceItem.Local(item)
                                                }
                                            },
                                            onLongClick = {
                                                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                                viewModel.toggleLocalItem(item.id)
                                            },
                                            onQuickOffload = { viewModel.offloadLocalItemImmediately(item) },
                                            onQuickDelete = { viewModel.selectOnlyLocalAndConfirm(item.id, SpaceConfirmAction.DELETE_LOCAL) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (!selectionMode) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(navBottom)
                        .background(colors.bg),
                )
            }

            // Sleek floating contextual action bar shown ONLY when items are selected
            AnimatedVisibility(
                visible = selectionMode,
                enter = slideInVertically(initialOffsetY = { it }) + fadeIn(),
                exit = slideOutVertically(targetOffsetY = { it }) + fadeOut(),
                modifier = Modifier.align(Alignment.BottomCenter),
            ) {
                SelectionActionBar(
                    isDriveMode = state.tab == SpaceTab.OFFLOADED,
                    count = if (state.tab == SpaceTab.OFFLOADED) state.driveSelection.count else state.localSelection.count,
                    totalBytes = if (state.tab == SpaceTab.OFFLOADED) state.driveSelection.totalBytes else state.localSelection.totalBytes,
                    allVisibleSelected = state.visibleSelection.allSelected,
                    offloadDisabled = state.driveExplicitlyUnconfigured,
                    onClear = viewModel::clearSelection,
                    onToggleSelectAll = viewModel::toggleSelectAllVisible,
                    onPrimaryAction = {
                        viewModel.requestConfirm(
                            if (state.tab == SpaceTab.OFFLOADED) SpaceConfirmAction.RESTORE else SpaceConfirmAction.OFFLOAD,
                        )
                    },
                    onDeleteAction = {
                        viewModel.requestConfirm(
                            if (state.tab == SpaceTab.OFFLOADED) SpaceConfirmAction.DELETE_DRIVE else SpaceConfirmAction.DELETE_LOCAL,
                        )
                    },
                )
            }
        }
    }

    // Single-item quick action sheet (on short tap outside selection mode)
    val activeFocus = focusedItem
    if (activeFocus != null) {
        val focusedPoster = when (activeFocus) {
            is FocusedSpaceItem.Local -> state.posterUrlFor(activeFocus.item)
            is FocusedSpaceItem.Drive -> state.posterUrlFor(activeFocus.item)
        }
        PcBottomSheet(
            onDismissRequest = { focusedItem = null },
            contentPadding = PaddingValues(0.dp),
        ) {
            SingleItemActionSheetContent(
                focused = activeFocus,
                posterUrl = focusedPoster,
                offloadDisabled = state.driveExplicitlyUnconfigured,
                onSelectMultiple = {
                    focusedItem = null
                    when (activeFocus) {
                        is FocusedSpaceItem.Local -> viewModel.toggleLocalItem(activeFocus.item.id)
                        is FocusedSpaceItem.Drive -> viewModel.toggleDriveItem(activeFocus.item.relPath)
                    }
                },
                onPrimaryAction = {
                    focusedItem = null
                    when (activeFocus) {
                        is FocusedSpaceItem.Local ->
                            viewModel.offloadLocalItemImmediately(activeFocus.item)
                        is FocusedSpaceItem.Drive ->
                            viewModel.restoreDriveItemImmediately(activeFocus.item)
                    }
                },
                onDeleteAction = {
                    focusedItem = null
                    when (activeFocus) {
                        is FocusedSpaceItem.Local ->
                            viewModel.selectOnlyLocalAndConfirm(activeFocus.item.id, SpaceConfirmAction.DELETE_LOCAL)
                        is FocusedSpaceItem.Drive ->
                            viewModel.selectOnlyDriveAndConfirm(activeFocus.item.relPath, SpaceConfirmAction.DELETE_DRIVE)
                    }
                },
            )
        }
    }

    // Confirmation bottom sheet
    val confirmAction = state.confirmAction
    if (confirmAction != null) {
        PcBottomSheet(
            onDismissRequest = viewModel::dismissConfirm,
            contentPadding = PaddingValues(0.dp),
        ) {
            ConfirmActionSheetContent(
                action = confirmAction,
                localSelection = state.localSelection,
                driveSelection = state.driveSelection,
                isBusy = state.isBusyAction,
                onDismiss = viewModel::dismissConfirm,
                onConfirm = viewModel::confirmPendingAction,
            )
        }
    }
}

/**
 * Single unified storage card combining HDD free/used bar and a compact Google Drive summary line.
 */
@Composable
private fun UnifiedStorageCard(
    hdd: SpaceHdd,
    drive: DriveStatusResponse?,
    highlightBytes: Long = 0L,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val reducedMotion = rememberReducedMotion()
    val total = hdd.totalBytes ?: 0L
    val used = hdd.usedBytes ?: 0L
    val free = hdd.freeBytes ?: 0L
    val predicted = hdd.predictedFreeBytes ?: free
    val usedFraction = if (total > 0L) (used.toDouble() / total.toDouble()).toFloat().coerceIn(0f, 1f) else 0f
    val highlightFraction = if (total > 0L && highlightBytes > 0L) {
        (highlightBytes.toDouble() / total.toDouble()).toFloat().coerceIn(0f, usedFraction)
    } else {
        0f
    }
    val baseUsedFraction = (usedFraction - highlightFraction).coerceAtLeast(0f)
    val pendingFraction = if (total > 0L && hdd.pendingBytes > 0L) {
        (hdd.pendingBytes.toDouble() / total.toDouble()).toFloat().coerceIn(0f, 1f - usedFraction)
    } else {
        0f
    }

    val lowNow = hdd.mounted && free < hdd.thresholdBytes
    val lowAfter = hdd.mounted && predicted < hdd.thresholdBytes
    val targetUsedBarColor = when {
        predicted < 0L -> colors.bad
        lowNow || lowAfter -> colors.warn
        else -> colors.text
    }
    val animatedUsedBarColor by animateColorAsState(
        targetValue = targetUsedBarColor,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeStandard, reducedMotion),
        label = "spaceUsedBarColor",
    )
    val animatedBaseUsed by animateFloatAsState(
        targetValue = baseUsedFraction,
        animationSpec = PcMotion.floatSpec(PcMotion.MeterDuration, reducedMotion),
        label = "spaceBaseUsedFraction",
    )
    val animatedHighlight by animateFloatAsState(
        targetValue = highlightFraction,
        animationSpec = PcMotion.floatSpec(PcMotion.MeterDuration, reducedMotion),
        label = "spaceHighlightFraction",
    )
    val animatedPending by animateFloatAsState(
        targetValue = pendingFraction,
        animationSpec = PcMotion.floatSpec(PcMotion.MeterDuration, reducedMotion),
        label = "spacePendingFraction",
    )
    val hasPending = hdd.mounted && (hdd.pendingCount > 0 || hdd.pendingBytes > 0L)

    PcCard(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (!hdd.mounted) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Storage,
                        contentDescription = null,
                        tint = colors.warn,
                        modifier = Modifier.size(18.dp),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "HDD not mounted",
                            color = colors.warn,
                            style = type.cardTitle.copy(fontWeight = FontWeight.SemiBold),
                        )
                        if (hdd.mount.isNotBlank()) {
                            Text(
                                text = hdd.mount,
                                color = colors.textDim,
                                style = type.caption,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Bottom,
                ) {
                    val freeColor by animateColorAsState(
                        targetValue = if (lowNow) colors.warn else colors.text,
                        animationSpec = PcMotion.fadeSpec(PcMotion.FadeStandard, reducedMotion),
                        label = "spaceFreeColor",
                    )
                    Row(verticalAlignment = Alignment.Bottom) {
                        RollingNumberText(
                            text = formatBytes(free),
                            color = freeColor,
                            style = type.metricValue.copy(fontWeight = FontWeight.SemiBold),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            label = "spaceFreeGbRoll",
                        )
                        Text(
                            text = " free",
                            color = freeColor,
                            style = type.metricValue.copy(fontWeight = FontWeight.SemiBold),
                            maxLines = 1,
                        )
                    }
                    RollingNumberText(
                        text = "${formatBytes(used)} / ${formatBytes(total)}",
                        color = colors.textDim,
                        style = type.caption.tabular(),
                        maxLines = 1,
                        textAlign = TextAlign.End,
                        label = "spaceUsedTotalRoll",
                    )
                }

                // Segmented horizontal HDD bar: base used + filtered/selected mint slice + pending downloads
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(CircleShape)
                        .background(colors.surfaceRaised),
                ) {
                    val barWidth = maxWidth
                    Row(modifier = Modifier.fillMaxSize()) {
                        if (animatedBaseUsed > 0.001f) {
                            Box(
                                modifier = Modifier
                                    .fillMaxHeight()
                                    .width(barWidth * animatedBaseUsed)
                                    .background(animatedUsedBarColor),
                            )
                        }
                        if (animatedHighlight > 0.001f) {
                            Box(
                                modifier = Modifier
                                    .fillMaxHeight()
                                    .width(barWidth * animatedHighlight)
                                    .background(colors.accent),
                            )
                        }
                        if (animatedPending > 0.001f) {
                            Box(
                                modifier = Modifier
                                    .fillMaxHeight()
                                    .width(barWidth * animatedPending)
                                    .background(colors.warn),
                            )
                        }
                    }
                }

                if (hasPending) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val dlSuffix = if (hdd.pendingCount == 1) "" else "s"
                        val unknownSuffix = if (hdd.pendingUnknown > 0) " (+${hdd.pendingUnknown})" else ""
                        Text(
                            text = "After ${hdd.pendingCount} download$dlSuffix$unknownSuffix",
                            color = colors.textDim,
                            style = type.caption.tabular(),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        RollingNumberText(
                            text = if (predicted >= 0L) {
                                "${formatBytes(predicted)} free"
                            } else {
                                "${formatBytes(abs(predicted))} short"
                            },
                            color = when {
                                predicted < 0L -> colors.bad
                                lowAfter -> colors.warn
                                else -> colors.textDim
                            },
                            style = type.caption.tabular().copy(fontWeight = FontWeight.Medium),
                            maxLines = 1,
                            textAlign = TextAlign.End,
                            label = "spacePredictedRoll",
                        )
                    }
                }
            }

            // Compact Google Drive offloaded summary line inside the same card
            if (drive != null) {
                HorizontalDivider(color = colors.hairline, thickness = 0.5.dp)
                val quota = drive.quota
                val dTotal = quota?.totalBytes ?: 0L
                val dUsed = quota?.usedBytes ?: 0L
                val countLabel = "${drive.items.size} offloaded"
                val driveLeftText = when {
                    !drive.configured -> "Drive · Not configured"
                    !drive.mounted -> "Drive · Mount offline · $countLabel"
                    else -> "Drive · $countLabel"
                }
                val driveRightText = if (drive.configured && dTotal > 0L) {
                    "${formatBytes(dUsed)} / ${formatBytes(dTotal)}"
                } else {
                    null
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = if (drive.configured && drive.mounted) Icons.Rounded.CloudDone else Icons.Rounded.CloudOff,
                        contentDescription = null,
                        tint = if (drive.configured && !drive.mounted) colors.warn else colors.textFaint,
                        modifier = Modifier.size(15.dp),
                    )
                    RollingNumberText(
                        text = driveLeftText,
                        color = if (drive.configured && !drive.mounted) colors.warn else colors.textDim,
                        style = type.caption.tabular(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                        label = "spaceDriveLeftRoll",
                    )
                    if (driveRightText != null) {
                        RollingNumberText(
                            text = driveRightText,
                            color = colors.textFaint,
                            style = type.caption.tabular(),
                            maxLines = 1,
                            textAlign = TextAlign.End,
                            label = "spaceDriveRightRoll",
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ActiveTransfersCard(
    jobs: List<TransferJob>,
    cancellingJobId: String?,
    onCancel: (String) -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    PcCard {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CloudSync,
                        contentDescription = null,
                        tint = colors.textDim,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = "Active transfers",
                        color = colors.text,
                        style = type.cardTitle.copy(fontWeight = FontWeight.SemiBold),
                    )
                }
                PcPill(
                    label = "${jobs.size} active",
                    tone = PcTone.Dim,
                    showDot = true,
                )
            }

            jobs.forEachIndexed { idx, job ->
                if (idx > 0) {
                    HorizontalDivider(color = colors.hairline, thickness = 0.5.dp)
                }
                val isCopying = job.status == "copying"
                val isVerifying = job.status == "verifying"
                val isCleaning = job.status == "cleaning"
                val tone = when {
                    isVerifying -> PcTone.Warn
                    job.status == "queued" -> PcTone.Dim
                    else -> PcTone.Accent
                }
                val metaParts = buildList {
                    when {
                        isCopying -> {
                            add("${job.pct.toInt()}%")
                            if (job.speedBps > 0L) add(formatRate(job.speedBps))
                            val eta = job.etaS
                            if (eta != null && eta > 0L) add("${formatDuration(eta)} left")
                        }
                        isVerifying -> add("Checking MD5 hashes")
                        isCleaning -> add(if (job.isOffload) "Removing local copy" else "Cleaning remote copy")
                        else -> add(formatBytes(job.sizeBytes))
                    }
                }
                val progress = when {
                    job.status == "queued" -> 0f
                    isVerifying || isCleaning -> 1f
                    else -> (job.pct / 100.0).toFloat().coerceIn(0f, 1f)
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = buildString {
                                    append(job.title)
                                    if (!job.subtitle.isNullOrBlank()) {
                                        append(" · ")
                                        append(job.subtitle)
                                    }
                                },
                                color = colors.text,
                                style = type.cardTitle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = metaParts.joinToString(" · "),
                                color = colors.textDim,
                                style = type.caption.tabular(),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        PcPill(label = transferStatusLabel(job), tone = tone)
                    }

                    PcProgressBar(
                        progress = progress,
                        color = if (isVerifying) colors.warn else colors.accent,
                        height = 4.dp,
                    )

                    if (job.canCancel) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            PcButton(
                                label = "Cancel",
                                variant = PcButtonVariant.Subtle,
                                compact = true,
                                busy = cancellingJobId == job.id,
                                onClick = { onCancel(job.id) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SpaceSearchField(
    query: String,
    placeholder: String,
    focusRequester: FocusRequester,
    onQueryChange: (String) -> Unit,
    onSearchSubmit: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 44.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(colors.surface)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = Icons.Rounded.Search,
            contentDescription = null,
            tint = colors.textFaint,
            modifier = Modifier.size(18.dp),
        )
        Box(modifier = Modifier.weight(1f)) {
            if (query.isEmpty()) {
                Text(
                    text = placeholder,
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
                textStyle = type.body.tabular().copy(color = colors.text),
                cursorBrush = SolidColor(colors.accent),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { onSearchSubmit() }),
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focusRequester),
            )
        }
        if (query.isNotEmpty()) {
            IconButton(
                onClick = { onQueryChange("") },
                modifier = Modifier.size(32.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Clear search",
                    tint = colors.textDim,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
private fun FilterAndSortBar(
    tab: SpaceTab,
    localStatusChip: LocalStatusChip,
    driveKindFilter: SpaceFilter,
    sort: SpaceSort,
    visibleCount: Int,
    horizontalPadding: Dp = 18.dp,
    onSelectLocalChip: (LocalStatusChip) -> Unit,
    onSelectDriveFilter: (SpaceFilter) -> Unit,
    onSelectSort: (SpaceSort) -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    var sortMenuExpanded by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxWidth()) {
        // Filter chip rail aligned with list below
        val chipListState = rememberLazyListState()
        LazyRow(
            state = chipListState,
            modifier = Modifier
                .fillMaxWidth()
                .pcHorizontalWheelScroll(chipListState),
            contentPadding = PaddingValues(horizontal = horizontalPadding),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (tab == SpaceTab.OFFLOADED) {
                items(SpaceFilter.entries, key = { "drive_${it.name}" }) { filter ->
                    FilterChipButton(
                        label = filter.label,
                        selected = driveKindFilter == filter,
                        onClick = { onSelectDriveFilter(filter) },
                    )
                }
            } else {
                items(LocalStatusChip.entries, key = { "local_${it.name}" }) { chip ->
                    FilterChipButton(
                        label = chip.label,
                        selected = localStatusChip == chip,
                        onClick = { onSelectLocalChip(chip) },
                    )
                }
            }
        }

        // Labeled item count + Sort trigger aligned with the list below
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = horizontalPadding),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RollingNumberText(
                text = if (visibleCount > 0) {
                    formatSpaceCountLabel(tab = tab, driveKindFilter = driveKindFilter, count = visibleCount)
                } else {
                    ""
                },
                color = colors.textDim,
                style = type.caption.tabular().copy(fontWeight = FontWeight.Medium),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                label = "spaceVisibleCountRoll",
            )

            Box {
                val sortInteraction = remember { MutableInteractionSource() }
                Box(
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .clickable(
                            role = Role.Button,
                            interactionSource = sortInteraction,
                            indication = null,
                            onClick = { sortMenuExpanded = true },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(
                        modifier = Modifier
                            .height(34.dp)
                            .clip(CircleShape)
                            .background(colors.surface)
                            .border(0.5.dp, colors.hairline, CircleShape)
                            .indication(sortInteraction, ripple())
                            .padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.Sort,
                            contentDescription = "Sort",
                            tint = colors.textDim,
                            modifier = Modifier.size(15.dp),
                        )
                        Text(
                            text = if (tab == SpaceTab.OFFLOADED && sort == SpaceSort.WATCHED) "Recent" else sort.label,
                            color = colors.textDim,
                            style = type.caption.copy(fontWeight = FontWeight.Medium),
                            maxLines = 1,
                        )
                    }
                }

                DropdownMenu(
                    expanded = sortMenuExpanded,
                    onDismissRequest = { sortMenuExpanded = false },
                    containerColor = if (colors.isDark) colors.surfaceRaised else colors.surface,
                ) {
                    SpaceSort.entries.forEach { option ->
                        val label = if (tab == SpaceTab.OFFLOADED && option == SpaceSort.WATCHED) {
                            "Recent"
                        } else {
                            option.label
                        }
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = label,
                                    color = if (sort == option) colors.text else colors.textDim,
                                    style = type.body.copy(
                                        fontWeight = if (sort == option) FontWeight.SemiBold else FontWeight.Normal,
                                    ),
                                )
                            },
                            trailingIcon = if (sort == option) {
                                {
                                    Icon(
                                        imageVector = Icons.Rounded.Check,
                                        contentDescription = null,
                                        tint = colors.accent,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            } else {
                                null
                            },
                            onClick = {
                                sortMenuExpanded = false
                                onSelectSort(option)
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FilterChipButton(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val reducedMotion = rememberReducedMotion()
    val interactionSource = remember { MutableInteractionSource() }
    val chipBg by animateColorAsState(
        targetValue = if (selected) colors.accentSoft else colors.surface,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
        label = "spaceChipBg_$label",
    )
    val chipBorder by animateColorAsState(
        targetValue = if (selected) Color.Transparent else colors.hairline,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
        label = "spaceChipBorder_$label",
    )
    val chipFg by animateColorAsState(
        targetValue = if (selected) colors.accent else colors.textDim,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
        label = "spaceChipFg_$label",
    )
    Box(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .pcPressScale(interactionSource = interactionSource, pressedScale = 0.96f)
            .clickable(
                role = Role.Tab,
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .height(36.dp)
                .clip(CircleShape)
                .background(chipBg)
                .border(
                    width = if (selected) 0.dp else 0.5.dp,
                    color = chipBorder,
                    shape = CircleShape,
                )
                .indication(interactionSource, ripple())
                .padding(horizontal = 14.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                color = chipFg,
                style = type.caption.copy(
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                ),
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun SpacePosterThumbnail(
    posterUrl: String?,
    isSeason: Boolean,
    selected: Boolean,
    selectionMode: Boolean,
    locked: Boolean,
    width: Dp = 36.dp,
    height: Dp = 52.dp,
) {
    val colors = LocalPcColors.current
    val shape = RoundedCornerShape(6.dp)
    Box(
        modifier = Modifier
            .size(width = width, height = height)
            .clip(shape)
            .background(colors.surfaceRaised)
            .alpha(if (locked) 0.45f else 1f),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = if (isSeason) Icons.Rounded.Tv else Icons.Rounded.Movie,
            contentDescription = null,
            tint = colors.textFaint,
            modifier = Modifier.size(18.dp),
        )
        if (!posterUrl.isNullOrBlank()) {
            AsyncImage(
                model = posterUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize(),
            )
        }
        if (!locked && selected) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(colors.overlay),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(colors.accent),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = "Selected",
                        tint = colors.onAccent,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        } else if (!locked && selectionMode) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(3.dp)
                    .size(14.dp)
                    .clip(CircleShape)
                    .background(colors.overlay)
                    .border(1.dp, colors.onMediaDim, CircleShape),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CandidateRow(
    item: SpaceCandidate,
    posterUrl: String?,
    selectionMode: Boolean,
    selected: Boolean,
    activeJob: TransferJob?,
    showDivider: Boolean,
    offloadDisabled: Boolean = false,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onQuickOffload: (() -> Unit)? = null,
    onQuickDelete: (() -> Unit)? = null,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val windowInfo = LocalPcWindowInfo.current
    val locked = activeJob != null
    val subParts = buildList {
        if (!item.subtitle.isNullOrBlank()) add(item.subtitle)
        else if (item.year != null) add(item.year.toString())
        if (item.isSeason && item.episodeCount != null && item.episodeCount > 0) {
            add("${item.episodeCount} ep")
        }
    }

    var menuExpanded by remember { mutableStateOf(false) }
    var menuAnchor by remember { mutableStateOf(Offset.Zero) }

    Box(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(if (!locked && selected) colors.surfaceRaised else colors.surface)
                    .pcHoverHighlight(enabled = !locked)
                    .onSecondaryClick(enabled = !locked) { offset ->
                        menuAnchor = offset
                        menuExpanded = true
                    }
                    .combinedClickable(
                        enabled = !locked,
                        onClick = onClick,
                        onLongClick = onLongClick,
                    )
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SpacePosterThumbnail(
                posterUrl = posterUrl,
                isSeason = item.isSeason,
                selected = selected,
                selectionMode = selectionMode,
                locked = locked,
            )

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = item.title,
                    color = if (locked) colors.textDim else colors.text,
                    style = type.cardTitle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (subParts.isNotEmpty()) {
                        Text(
                            text = subParts.joinToString(" · "),
                            color = colors.textDim,
                            style = type.caption.tabular(),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (activeJob != null) {
                        InFlightBadge(job = activeJob)
                    } else if (item.isWatched) {
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = "Watched",
                            tint = colors.textFaint,
                            modifier = Modifier.size(13.dp),
                        )
                        if (item.warnUnwatched && item.unwatchedUsers.isNotEmpty()) {
                            Text(
                                text = "${item.unwatchedUsers.joinToString(", ")} unwatched",
                                color = colors.warn,
                                style = type.micro,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            Text(
                text = formatBytes(item.sizeBytes),
                color = if (locked) colors.textDim else colors.text,
                style = type.body.tabular().copy(fontWeight = FontWeight.Medium),
                maxLines = 1,
            )

            if (!windowInfo.isCompact && !locked && !selectionMode) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (onQuickOffload != null && !offloadDisabled) {
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(colors.surfaceRaised)
                                .pcHoverHighlight()
                                .clickable(onClick = onQuickOffload),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.CloudUpload,
                                contentDescription = "Offload to Google Drive",
                                tint = colors.accent,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                    if (onQuickDelete != null) {
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(colors.badSoft)
                                .pcHoverHighlight()
                                .clickable(onClick = onQuickDelete),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Delete,
                                contentDescription = "Delete local copy",
                                tint = colors.bad,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }
        }

            if (showDivider) {
                HorizontalDivider(
                    color = colors.hairline,
                    thickness = 0.5.dp,
                    modifier = Modifier.padding(start = 64.dp),
                )
            }
        }

        PcContextDropdownMenu(
            expanded = menuExpanded,
            onDismissRequest = { menuExpanded = false },
            anchorOffset = menuAnchor,
            headerTitle = item.title,
            headerSubtitle = formatBytes(item.sizeBytes),
        ) {
            if (onQuickOffload != null && !offloadDisabled) {
                PcContextMenuItem(
                    label = "Offload to Drive",
                    icon = Icons.Rounded.CloudUpload,
                    iconTint = colors.accent,
                    onClick = {
                        menuExpanded = false
                        onQuickOffload()
                    },
                )
            }
            PcContextMenuItem(
                label = if (selected) "Deselect" else "Select for batch action",
                icon = Icons.Rounded.Check,
                iconTint = colors.accent,
                onClick = {
                    menuExpanded = false
                    onLongClick()
                },
            )
            if (onQuickDelete != null) {
                PcContextMenuItem(
                    label = "Delete local files…",
                    icon = Icons.Rounded.Delete,
                    danger = true,
                    onClick = {
                        menuExpanded = false
                        onQuickDelete()
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DriveItemRow(
    item: DriveItem,
    posterUrl: String?,
    selectionMode: Boolean,
    selected: Boolean,
    activeJob: TransferJob?,
    showDivider: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onQuickRestore: (() -> Unit)? = null,
    onQuickDelete: (() -> Unit)? = null,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val windowInfo = LocalPcWindowInfo.current
    val locked = activeJob != null
    val subParts = buildList {
        if (!item.subtitle.isNullOrBlank()) add(item.subtitle)
        else if (item.year != null) add(item.year.toString())
        if (item.isSeason && item.episodeCount != null && item.episodeCount > 0) {
            add("${item.episodeCount} ep")
        }
    }

    var menuExpanded by remember { mutableStateOf(false) }
    var menuAnchor by remember { mutableStateOf(Offset.Zero) }

    Box(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(if (!locked && selected) colors.surfaceRaised else colors.surface)
                    .pcHoverHighlight(enabled = !locked)
                    .onSecondaryClick(enabled = !locked) { offset ->
                        menuAnchor = offset
                        menuExpanded = true
                    }
                    .combinedClickable(
                        enabled = !locked,
                        onClick = onClick,
                        onLongClick = onLongClick,
                    )
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SpacePosterThumbnail(
                posterUrl = posterUrl,
                isSeason = item.isSeason,
                selected = selected,
                selectionMode = selectionMode,
                locked = locked,
            )

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = item.title,
                    color = if (locked) colors.textDim else colors.text,
                    style = type.cardTitle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )

                if (subParts.isNotEmpty() || activeJob != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (subParts.isNotEmpty()) {
                            Text(
                                text = subParts.joinToString(" · "),
                                color = colors.textDim,
                                style = type.caption.tabular(),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (activeJob != null) {
                            InFlightBadge(job = activeJob)
                        }
                    }
                }
            }

            Text(
                text = formatBytes(item.sizeBytes),
                color = if (locked) colors.textDim else colors.text,
                style = type.body.tabular().copy(fontWeight = FontWeight.Medium),
                maxLines = 1,
            )

            if (!windowInfo.isCompact && !locked && !selectionMode) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (onQuickRestore != null) {
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(colors.surfaceRaised)
                                .pcHoverHighlight()
                                .clickable(onClick = onQuickRestore),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.CloudDownload,
                                contentDescription = "Restore to HDD",
                                tint = colors.accent,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                    if (onQuickDelete != null) {
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(colors.badSoft)
                                .pcHoverHighlight()
                                .clickable(onClick = onQuickDelete),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Delete,
                                contentDescription = "Delete from Drive",
                                tint = colors.bad,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }
        }

            if (showDivider) {
                HorizontalDivider(
                    color = colors.hairline,
                    thickness = 0.5.dp,
                    modifier = Modifier.padding(start = 64.dp),
                )
            }
        }

        PcContextDropdownMenu(
            expanded = menuExpanded,
            onDismissRequest = { menuExpanded = false },
            anchorOffset = menuAnchor,
            headerTitle = item.title,
            headerSubtitle = formatBytes(item.sizeBytes),
        ) {
            if (onQuickRestore != null) {
                PcContextMenuItem(
                    label = "Restore to HDD",
                    icon = Icons.Rounded.CloudDownload,
                    iconTint = colors.accent,
                    onClick = {
                        menuExpanded = false
                        onQuickRestore()
                    },
                )
            }
            PcContextMenuItem(
                label = if (selected) "Deselect" else "Select for batch action",
                icon = Icons.Rounded.Check,
                iconTint = colors.accent,
                onClick = {
                    menuExpanded = false
                    onLongClick()
                },
            )
            if (onQuickDelete != null) {
                PcContextMenuItem(
                    label = "Delete from Drive…",
                    icon = Icons.Rounded.Delete,
                    danger = true,
                    onClick = {
                        menuExpanded = false
                        onQuickDelete()
                    },
                )
            }
        }
    }
}

@Composable
private fun InFlightBadge(job: TransferJob) {
    val tone = if (job.status == "queued") PcTone.Dim else PcTone.Accent
    PcPill(
        label = inFlightBadgeLabel(job),
        tone = tone,
        showDot = true,
    )
}

/**
 * Floating contextual multi-select action bar shown only while items are selected.
 */
@Composable
private fun SelectionActionBar(
    isDriveMode: Boolean,
    count: Int,
    totalBytes: Long,
    allVisibleSelected: Boolean,
    offloadDisabled: Boolean,
    onClear: () -> Unit,
    onToggleSelectAll: () -> Unit,
    onPrimaryAction: () -> Unit,
    onDeleteAction: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val windowInfo = LocalPcWindowInfo.current
    val shape = RoundedCornerShape(18.dp)
    val barBg = if (colors.isDark) colors.surfaceRaised else colors.surface

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 14.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (!windowInfo.isCompact) {
            // Sleek centered horizontal desktop batch toolbar
            Row(
                modifier = Modifier
                    .widthIn(max = 700.dp)
                    .fillMaxWidth()
                    .clip(shape)
                    .background(barBg)
                    .border(0.5.dp, colors.hairline, shape)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Clear selection",
                    tint = colors.textDim,
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .pcHoverHighlight()
                        .clickable(onClick = onClear),
                )
                RollingNumberText(
                    text = "$count selected · ${formatBytes(totalBytes)}",
                    color = colors.text,
                    style = type.body.tabular().copy(fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                    label = "spaceSelectionTotalRoll",
                )
                Text(
                    text = if (allVisibleSelected) "Deselect all" else "Select all",
                    color = colors.accent,
                    style = type.caption.copy(fontWeight = FontWeight.Medium),
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .pcHoverHighlight()
                        .clickable(onClick = onToggleSelectAll)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                )
                PcButton(
                    label = if (isDriveMode) "Restore" else "Offload",
                    icon = if (isDriveMode) Icons.Rounded.CloudDownload else Icons.Rounded.CloudUpload,
                    variant = PcButtonVariant.Primary,
                    compact = true,
                    enabled = isDriveMode || !offloadDisabled,
                    onClick = onPrimaryAction,
                )
                PcButton(
                    label = "Delete",
                    icon = Icons.Rounded.Delete,
                    variant = PcButtonVariant.Danger,
                    compact = true,
                    onClick = onDeleteAction,
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(barBg)
                    .border(0.5.dp, colors.hairline, shape)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Clear selection",
                        tint = colors.textDim,
                        modifier = Modifier
                            .size(20.dp)
                            .clip(CircleShape)
                            .clickable(onClick = onClear),
                    )
                    RollingNumberText(
                        text = "$count selected · ${formatBytes(totalBytes)}",
                        color = colors.text,
                        style = type.body.tabular().copy(fontWeight = FontWeight.SemiBold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                        label = "spaceSelectionTotalRoll",
                    )
                    Text(
                        text = if (allVisibleSelected) "Deselect all" else "Select all",
                        color = colors.accent,
                        style = type.caption.copy(fontWeight = FontWeight.Medium),
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable(onClick = onToggleSelectAll)
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PcButton(
                        label = if (isDriveMode) "Restore" else "Offload",
                        icon = if (isDriveMode) Icons.Rounded.CloudDownload else Icons.Rounded.CloudUpload,
                        variant = PcButtonVariant.Primary,
                        compact = true,
                        enabled = isDriveMode || !offloadDisabled,
                        onClick = onPrimaryAction,
                        modifier = Modifier.weight(1f),
                    )
                    PcButton(
                        label = "Delete",
                        icon = Icons.Rounded.Delete,
                        variant = PcButtonVariant.Danger,
                        compact = true,
                        onClick = onDeleteAction,
                        modifier = Modifier.weight(0.85f),
                    )
                }
            }
        }
    }
}

@Composable
private fun SingleItemActionSheetContent(
    focused: FocusedSpaceItem,
    posterUrl: String?,
    offloadDisabled: Boolean,
    onSelectMultiple: () -> Unit,
    onPrimaryAction: () -> Unit,
    onDeleteAction: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val isDrive = focused is FocusedSpaceItem.Drive
    val title = when (focused) {
        is FocusedSpaceItem.Local -> focused.item.title
        is FocusedSpaceItem.Drive -> focused.item.title
    }
    val subtitle = when (focused) {
        is FocusedSpaceItem.Local -> {
            val local = focused.item
            buildList {
                val sub = local.subtitle
                if (!sub.isNullOrBlank()) add(sub)
                else if (local.year != null) add(local.year.toString())
                if (local.isSeason && local.episodeCount != null && local.episodeCount > 0) {
                    add("${local.episodeCount} ep")
                }
                add(formatBytes(local.sizeBytes))
            }.joinToString(" · ")
        }
        is FocusedSpaceItem.Drive -> {
            val driveItem = focused.item
            buildList {
                val sub = driveItem.subtitle
                if (!sub.isNullOrBlank()) add(sub)
                else if (driveItem.year != null) add(driveItem.year.toString())
                if (driveItem.isSeason && driveItem.episodeCount != null && driveItem.episodeCount > 0) {
                    add("${driveItem.episodeCount} ep")
                }
                add(formatBytes(driveItem.sizeBytes))
            }.joinToString(" · ")
        }
    }
    val isSeason = when (focused) {
        is FocusedSpaceItem.Local -> focused.item.isSeason
        is FocusedSpaceItem.Drive -> focused.item.isSeason
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 18.dp, end = 18.dp, top = 4.dp, bottom = 18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SpacePosterThumbnail(
                posterUrl = posterUrl,
                isSeason = isSeason,
                selected = false,
                selectionMode = false,
                locked = false,
                width = 42.dp,
                height = 60.dp,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = title,
                    color = colors.text,
                    style = type.collapsedTitle,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    color = colors.textDim,
                    style = type.caption.tabular(),
                )
                if (focused is FocusedSpaceItem.Local) {
                    val watchedInfo = when {
                        focused.item.watchedUsers.isNotEmpty() ->
                            "Watched by ${focused.item.watchedUsers.joinToString(", ")}"
                        focused.item.isWatched -> "Watched"
                        else -> "Not watched yet"
                    }
                    Text(
                        text = watchedInfo,
                        color = colors.textFaint,
                        style = type.caption,
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PcButton(
                label = if (isDrive) "Restore" else "Offload",
                icon = if (isDrive) Icons.Rounded.CloudDownload else Icons.Rounded.CloudUpload,
                variant = PcButtonVariant.Primary,
                enabled = isDrive || !offloadDisabled,
                onClick = onPrimaryAction,
                modifier = Modifier.weight(1f),
            )
            PcButton(
                label = "Delete",
                icon = Icons.Rounded.Delete,
                variant = PcButtonVariant.Danger,
                onClick = onDeleteAction,
                modifier = Modifier.weight(0.9f),
            )
        }

        PcButton(
            label = "Select multiple",
            icon = Icons.Rounded.CheckCircle,
            variant = PcButtonVariant.Subtle,
            onClick = onSelectMultiple,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun ConfirmActionSheetContent(
    action: SpaceConfirmAction,
    localSelection: LocalSelectionSummary,
    driveSelection: DriveSelectionSummary,
    isBusy: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val isLocal = action == SpaceConfirmAction.DELETE_LOCAL || action == SpaceConfirmAction.OFFLOAD
    val count = if (isLocal) localSelection.count else driveSelection.count
    val totalBytes = if (isLocal) localSelection.totalBytes else driveSelection.totalBytes

    val title = when (action) {
        SpaceConfirmAction.OFFLOAD -> "Offload ${formatBytes(totalBytes)}?"
        SpaceConfirmAction.DELETE_LOCAL -> "Delete ${formatBytes(totalBytes)}?"
        SpaceConfirmAction.RESTORE -> "Restore ${formatBytes(totalBytes)}?"
        SpaceConfirmAction.DELETE_DRIVE -> "Delete ${formatBytes(totalBytes)} from Drive?"
    }
    val description = when (action) {
        SpaceConfirmAction.OFFLOAD ->
            "Uploads to Google Drive, verifies MD5 hashes, then removes the local HDD copy. Items stay playable in Jellyfin via the VFS mount."
        SpaceConfirmAction.DELETE_LOCAL ->
            "Permanently removes local files and cleans up torrent copies. Frees ${formatBytes(totalBytes)} on your HDD."
        SpaceConfirmAction.RESTORE ->
            "Copies back to the local HDD, verifies MD5 hashes, then removes the Google Drive copy."
        SpaceConfirmAction.DELETE_DRIVE ->
            "Permanently removes these items from Google Drive. They will no longer play in Jellyfin."
    }
    val confirmLabel = when (action) {
        SpaceConfirmAction.OFFLOAD -> "Offload"
        SpaceConfirmAction.DELETE_LOCAL -> "Delete"
        SpaceConfirmAction.RESTORE -> "Restore"
        SpaceConfirmAction.DELETE_DRIVE -> "Delete from Drive"
    }
    val confirmIcon = when (action) {
        SpaceConfirmAction.OFFLOAD -> Icons.Rounded.CloudUpload
        SpaceConfirmAction.RESTORE -> Icons.Rounded.CloudDownload
        SpaceConfirmAction.DELETE_LOCAL, SpaceConfirmAction.DELETE_DRIVE -> Icons.Rounded.Delete
    }
    val confirmVariant = when (action) {
        SpaceConfirmAction.OFFLOAD, SpaceConfirmAction.RESTORE -> PcButtonVariant.Primary
        SpaceConfirmAction.DELETE_LOCAL, SpaceConfirmAction.DELETE_DRIVE -> PcButtonVariant.Danger
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                color = colors.text,
                style = type.collapsedTitle.tabular(),
                modifier = Modifier.weight(1f),
            )
            Spacer(modifier = Modifier.width(8.dp))
            PcPill(
                label = "$count item${if (count == 1) "" else "s"}",
                tone = PcTone.Dim,
            )
        }

        Text(
            text = description,
            color = colors.textDim,
            style = type.body,
        )

        if (action == SpaceConfirmAction.DELETE_LOCAL && localSelection.unwatched.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.warnSoft)
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Warning,
                        contentDescription = null,
                        tint = colors.warn,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = "Not watched by others",
                        color = colors.warn,
                        style = type.caption.copy(fontWeight = FontWeight.SemiBold),
                    )
                }
                localSelection.unwatched.forEach { item ->
                    val sub = if (!item.subtitle.isNullOrBlank()) " · ${item.subtitle}" else ""
                    Text(
                        text = "• ${item.title}$sub (${item.unwatchedUsers.joinToString(", ")})",
                        color = colors.text,
                        style = type.caption,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 220.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (isLocal) {
                localSelection.selected.forEach { item ->
                    ConfirmItemRow(
                        title = item.title,
                        subtitle = item.subtitle,
                        sizeBytes = item.sizeBytes,
                    )
                }
            } else {
                driveSelection.selected.forEach { item ->
                    ConfirmItemRow(
                        title = item.title,
                        subtitle = item.subtitle,
                        sizeBytes = item.sizeBytes,
                    )
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PcButton(
                label = "Cancel",
                variant = PcButtonVariant.Subtle,
                enabled = !isBusy,
                onClick = onDismiss,
                modifier = Modifier.weight(1f),
            )
            PcButton(
                label = confirmLabel,
                icon = confirmIcon,
                variant = confirmVariant,
                busy = isBusy,
                onClick = onConfirm,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun ConfirmItemRow(
    title: String,
    subtitle: String?,
    sizeBytes: Long,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = if (!subtitle.isNullOrBlank()) "$title · $subtitle" else title,
            color = colors.textDim,
            style = type.body,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = formatBytes(sizeBytes),
            color = colors.text,
            style = type.caption.tabular().copy(fontWeight = FontWeight.Medium),
            maxLines = 1,
        )
    }
}

@Composable
private fun FreeFeedbackCard(
    feedback: SpaceFreeResponse,
    onDismiss: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val failedCount = feedback.results.count { !it.ok }
    val hasWarnings = feedback.warnings.isNotEmpty() || feedback.results.any { it.warnings.isNotEmpty() }
    val title = when {
        failedCount == 0 -> "Freed ${formatBytes(feedback.freedBytes)}"
        failedCount == feedback.results.size -> "Could not free selected items"
        else -> "Freed ${formatBytes(feedback.freedBytes)} · $failedCount failed"
    }
    val accentColor = when {
        failedCount == feedback.results.size && feedback.results.isNotEmpty() -> colors.bad
        failedCount > 0 || hasWarnings -> colors.warn
        else -> colors.ok
    }

    PcCard {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = title,
                color = accentColor,
                style = type.cardTitle.tabular().copy(fontWeight = FontWeight.SemiBold),
            )
            feedback.results.forEach { res ->
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = if (res.ok) Icons.Rounded.Check else Icons.Rounded.Error,
                            contentDescription = null,
                            tint = if (res.ok) colors.ok else colors.bad,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = res.label.ifBlank { res.id },
                            color = colors.text,
                            style = type.caption,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (res.ok) {
                            Text(
                                text = formatBytes(res.freedBytes),
                                color = colors.textDim,
                                style = type.caption.tabular(),
                            )
                        }
                    }
                    if (!res.error.isNullOrBlank()) {
                        Text(
                            text = res.error,
                            color = colors.bad,
                            style = type.caption,
                            modifier = Modifier.padding(start = 20.dp),
                        )
                    }
                    res.warnings.forEach { w ->
                        Text(
                            text = w,
                            color = colors.warn,
                            style = type.caption,
                            modifier = Modifier.padding(start = 20.dp),
                        )
                    }
                }
            }
            feedback.warnings.forEach { w ->
                Text(text = w, color = colors.warn, style = type.caption)
            }
            PcButton(
                label = "Dismiss",
                variant = PcButtonVariant.Subtle,
                compact = true,
                onClick = onDismiss,
            )
        }
    }
}

@Composable
private fun DriveDeleteFeedbackCard(
    feedback: DriveDeleteResponse,
    onDismiss: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val title = if (feedback.ok) {
        "Deleted ${feedback.results.size} item${if (feedback.results.size == 1) "" else "s"} from Drive"
    } else {
        "Some Drive items could not be deleted"
    }

    PcCard {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = title,
                color = if (feedback.ok) colors.ok else colors.warn,
                style = type.cardTitle.copy(fontWeight = FontWeight.SemiBold),
            )
            feedback.results.filter { !it.ok }.forEach { res ->
                Text(
                    text = "${res.relPath}: ${res.error ?: "Failed"}",
                    color = colors.bad,
                    style = type.caption,
                )
            }
            PcButton(
                label = "Dismiss",
                variant = PcButtonVariant.Subtle,
                compact = true,
                onClick = onDismiss,
            )
        }
    }
}

@Composable
private fun StorageSummarySkeleton() {
    val colors = LocalPcColors.current
    PcCard(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Box(
                    modifier = Modifier
                        .width(120.dp)
                        .height(22.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(colors.surfaceRaised),
                )
                Box(
                    modifier = Modifier
                        .width(96.dp)
                        .height(14.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(colors.surfaceRaised),
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(5.dp)
                    .clip(CircleShape)
                    .background(colors.surfaceRaised),
            )
            HorizontalDivider(color = colors.hairline, thickness = 0.5.dp)
            Box(
                modifier = Modifier
                    .width(150.dp)
                    .height(13.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(colors.surfaceRaised),
            )
        }
    }
}

@Composable
private fun MediaListSkeleton() {
    val colors = LocalPcColors.current
    PcListCard {
        repeat(5) { idx ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(width = 36.dp, height = 52.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(colors.surfaceRaised),
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(0.65f + (idx % 3) * 0.1f)
                            .height(14.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(colors.surfaceRaised),
                    )
                    Box(
                        modifier = Modifier
                            .width(90.dp)
                            .height(11.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(colors.surfaceRaised),
                    )
                }
                Box(
                    modifier = Modifier
                        .width(52.dp)
                        .height(14.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(colors.surfaceRaised),
                )
            }
            if (idx < 4) {
                HorizontalDivider(
                    color = colors.hairline,
                    thickness = 0.5.dp,
                    modifier = Modifier.padding(start = 64.dp),
                )
            }
        }
    }
}
