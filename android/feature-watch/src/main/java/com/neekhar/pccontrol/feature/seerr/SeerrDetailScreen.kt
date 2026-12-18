package com.neekhar.pccontrol.feature.seerr

import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckBox
import androidx.compose.material.icons.rounded.CheckBoxOutlineBlank
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Group
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.OfflinePin
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PlayCircleOutline
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material.icons.rounded.Verified
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.neekhar.pccontrol.watchlib.R
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.TabularNumStyle
import com.neekhar.pccontrol.core.ui.PcStatusDot
import com.neekhar.pccontrol.core.ui.LocalPcWindowInfo
import com.neekhar.pccontrol.core.ui.PcBottomSheet
import com.neekhar.pccontrol.core.ui.PcButton
import com.neekhar.pccontrol.core.ui.PcButtonVariant
import com.neekhar.pccontrol.core.ui.PcCard
import com.neekhar.pccontrol.core.ui.PcConfirmDialog
import com.neekhar.pccontrol.core.ui.PcContentCrossfade
import com.neekhar.pccontrol.core.ui.PcContextDropdownMenu
import com.neekhar.pccontrol.core.ui.PcContextMenuItem
import com.neekhar.pccontrol.core.ui.PcDesktopHorizontalCarousel
import com.neekhar.pccontrol.core.ui.PcDesktopTwoColumnRow
import com.neekhar.pccontrol.core.ui.PcErrorBanner
import com.neekhar.pccontrol.core.ui.PcListCard
import com.neekhar.pccontrol.core.ui.PcListRow
import com.neekhar.pccontrol.core.ui.PcMotion
import com.neekhar.pccontrol.core.ui.PcPill
import com.neekhar.pccontrol.core.ui.PcProgressBar
import com.neekhar.pccontrol.core.ui.PcSectionLabel
import com.neekhar.pccontrol.core.ui.PcStatusBarScrim
import com.neekhar.pccontrol.core.ui.PcTone
import com.neekhar.pccontrol.core.ui.RollingNumberText
import com.neekhar.pccontrol.core.ui.onSecondaryClick
import com.neekhar.pccontrol.core.ui.pcHorizontalWheelScroll
import com.neekhar.pccontrol.core.ui.pcHoverHighlight
import com.neekhar.pccontrol.core.ui.pcPressScale
import com.neekhar.pccontrol.core.ui.rememberAdaptiveHorizontalPadding
import com.neekhar.pccontrol.core.ui.rememberReducedMotion
import com.neekhar.pccontrol.feature.space.TransferJob
import com.neekhar.pccontrol.feature.tvremote.TvRemoteUiState
import com.neekhar.pccontrol.feature.tvremote.TvRemoteViewModel
import com.neekhar.pccontrol.feature.tvremote.rememberSmartCastController
import com.neekhar.pccontrol.feature.watch.downloads.OfflineDownloadStatus
import com.neekhar.pccontrol.feature.watch.downloads.OfflineWatchItem
import com.neekhar.pccontrol.feature.watch.downloads.WatchDownloadProfile
import com.neekhar.pccontrol.feature.watch.downloads.WatchOfflineHelpers
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayGroupState
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayHelpers
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayOpenGroup
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SeerrDetailScreen(
    viewModel: SeerrDetailViewModel,
    onBack: () -> Unit,
    onOpenDetail: (mediaType: String, id: Int, seed: SeerrItem?) -> Unit,
    onOpenPerson: (id: Int, name: String, profilePath: String?) -> Unit,
    onPlayOnPhone: (jellyfinItemId: String?, tmdbId: Int?, mediaType: String?, season: Int?, episode: Int?, preferOffline: Boolean) -> Unit = { _, _, _, _, _, _ -> },
    onJoinSyncPlay: (groupId: String, jellyfinItemId: String?, tmdbId: Int?, mediaType: String?, preferOffline: Boolean) -> Unit = { _, _, _, _, _ -> },
    tvRemoteViewModel: TvRemoteViewModel? = null,
    onOpenTvRemote: () -> Unit = {},
    embeddedInPane: Boolean = false,
    onExpandFullScreen: (() -> Unit)? = null,
    onPlayOnPhoneVersion: ((jellyfinItemId: String?, tmdbId: Int?, mediaType: String?, season: Int?, episode: Int?, preferOffline: Boolean, mediaSourceId: String?) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val offlineItems by viewModel.offlineDownloads.collectAsStateWithLifecycle()
    val tvState: TvRemoteUiState? = if (tvRemoteViewModel != null) {
        tvRemoteViewModel.uiState.collectAsStateWithLifecycle().value
    } else {
        null
    }
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val windowInfo = LocalPcWindowInfo.current
    val context = LocalContext.current
    val item = state.item
    val hasBackdrop = !item?.backdrop.isNullOrBlank()
    var pendingDeleteOffline by remember { mutableStateOf<OfflineWatchItem?>(null) }
    var pendingDownloadMovie by remember { mutableStateOf(false) }
    var pendingDownloadEpisode by remember { mutableStateOf<WatchEpisode?>(null) }
    val navIcon = if (embeddedInPane) Icons.Rounded.Close else Icons.AutoMirrored.Rounded.ArrowBack
    val navDesc = if (embeddedInPane) "Close detail" else "Back"
    val useDesktopFullScreen = !embeddedInPane && windowInfo.isDesktopLayout
    val adaptiveSideInset = if (embeddedInPane || windowInfo.isCompact || useDesktopFullScreen) {
        0.dp
    } else {
        (rememberAdaptiveHorizontalPadding(maxWidth = 960.dp, minPadding = 0.dp)).coerceAtLeast(0.dp)
    }
    val desktopContentSidePad = if (useDesktopFullScreen) {
        rememberAdaptiveHorizontalPadding(maxWidth = 1220.dp, minPadding = 24.dp, wideContent = true)
    } else {
        18.dp
    }

    val offlineById = remember(offlineItems) {
        offlineItems.associateBy { it.jellyfinItemId }
    }
    val movieOfflineItem = remember(offlineItems, state.tmdbId, state.isTv) {
        if (state.isTv) {
            offlineItems.firstOrNull { it.tmdbId == state.tmdbId && it.isCompleted }
        } else {
            offlineItems.firstOrNull { it.tmdbId == state.tmdbId && it.mediaType == "movie" }
        }
    }

    val smartCast = rememberSmartCastController(
        tvRemoteViewModel = tvRemoteViewModel,
        onNoDevices = { msg -> viewModel.showPlayOnTvError(msg) },
    )

    val launchPhonePlayer: (String?, Int?, String?, Int?, Int?) -> Unit = { jfId, tid, mType, season, episode ->
        val local = jfId?.let { offlineById[it] }?.takeIf { it.isCompleted }
            ?: if (tid != null && tid > 0) {
                offlineItems.firstOrNull { it.tmdbId == tid && it.isCompleted }
            } else {
                null
            }
        val pickedMsId = if (mType == "movie") state.selectedMediaSourceId else null
        if (local != null) {
            if (onPlayOnPhoneVersion != null) {
                onPlayOnPhoneVersion(local.jellyfinItemId, null, local.mediaType, null, null, true, null)
            } else {
                onPlayOnPhone(local.jellyfinItemId, null, local.mediaType, null, null, true)
            }
        } else if (onPlayOnPhoneVersion != null) {
            onPlayOnPhoneVersion(jfId, tid, mType, season, episode, false, pickedMsId)
        } else {
            onPlayOnPhone(jfId, tid, mType, season, episode, false)
        }
    }

    LifecycleResumeEffect(viewModel) {
        if (!state.loading && state.item != null) {
            viewModel.refreshQuietly()
        }
        onPauseOrDispose {}
    }

    if (tvRemoteViewModel != null) {
        LifecycleResumeEffect(tvRemoteViewModel) {
            tvRemoteViewModel.setMiniBarOwnerActive("seerr_detail", true)
            onPauseOrDispose {
                tvRemoteViewModel.setMiniBarOwnerActive("seerr_detail", false)
            }
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.openTvRemoteEvents.collect {
            tvRemoteViewModel?.notifyPlaybackStarted()
            onOpenTvRemote()
        }
    }

    val openExternalUrl: (String) -> Unit = { url ->
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }
    }

    val runtimeStr = remember(item?.runtime) { SeerrHelpers.formatRuntime(item?.runtime) }
    val metaLine = remember(item, runtimeStr, state.isTv) {
        buildList {
            item?.year?.let { add(it.toString()) }
            runtimeStr?.let { add(if (state.isTv) "$it / ep" else it) }
            item?.certification?.takeIf { it.isNotBlank() }?.let { add(it) }
            if (state.isTv && (item?.numberOfSeasons ?: 0) > 0) {
                val n = item!!.numberOfSeasons!!
                add("$n ${if (n == 1) "season" else "seasons"}")
            }
        }.joinToString(" · ")
    }

    val kvRows = remember(item, state.isTv, runtimeStr) {
        buildDetailKvRows(item, state.isTv, runtimeStr)
    }

    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val listState = rememberLazyListState()
    val density = LocalDensity.current
    val reducedMotion = rememberReducedMotion()
    val entranceProgress = remember(state.mediaType, state.tmdbId) {
        Animatable(if (reducedMotion) 1f else 0f)
    }
    LaunchedEffect(state.mediaType, state.tmdbId, reducedMotion) {
        if (reducedMotion) {
            entranceProgress.snapTo(1f)
        } else {
            entranceProgress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = PcMotion.FadeStandard + 40, easing = PcMotion.EaseOut),
            )
        }
    }
    val heroSlidePx = remember(density) { with(density) { 12.dp.toPx() } }
    val backdropFadePx = remember(density) { with(density) { 140.dp.toPx() } }
    val statusBarScrimTarget by remember(hasBackdrop, listState, backdropFadePx) {
        derivedStateOf {
            if (!hasBackdrop) {
                1f
            } else if (listState.firstVisibleItemIndex > 0) {
                1f
            } else {
                (listState.firstVisibleItemScrollOffset.toFloat() / backdropFadePx).coerceIn(0f, 1f)
            }
        }
    }
    val statusBarScrimAlpha by animateFloatAsState(
        targetValue = statusBarScrimTarget,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
        label = "seerrDetailStatusScrim",
    )

    PullToRefreshBox(
        isRefreshing = state.refreshing,
        onRefresh = { viewModel.refresh() },
        modifier = modifier
            .fillMaxSize()
            .background(colors.bg),
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = adaptiveSideInset,
                end = adaptiveSideInset,
                bottom = 40.dp + navBottom,
            ),
        ) {
            if (useDesktopFullScreen) {
                // Cinematic Desktop Full-Screen Hero Banner + 2-Column Layout
                item(key = "desktop_hero") {
                    val backInteraction = remember { MutableInteractionSource() }
                    val isAvailable = item != null && (item.status == SeerrStatus.AVAILABLE || item.status == SeerrStatus.PARTIAL)
                    val hasCompletedOffline = movieOfflineItem?.isCompleted == true
                    val canPlayOnPhone = isAvailable || hasCompletedOffline
                    val projectorPrimary = isAvailable && tvRemoteViewModel != null
                    val mediaPills = SeerrHelpers.mediaBadgePills(item?.mediaBadges)
                    val playOnPhoneAction: () -> Unit = {
                        if (item != null) {
                            val targetJfId = when {
                                hasCompletedOffline && !state.isTv -> movieOfflineItem?.jellyfinItemId
                                !item.resumeJellyfinItemId.isNullOrBlank() -> item.resumeJellyfinItemId
                                hasCompletedOffline -> movieOfflineItem?.jellyfinItemId
                                else -> null
                            }
                            val targetMediaType = if (state.isTv && !item.resumeJellyfinItemId.isNullOrBlank()) {
                                "episode"
                            } else {
                                state.mediaType
                            }
                            launchPhonePlayer(
                                targetJfId,
                                item.id,
                                targetMediaType,
                                if (state.isTv) item.resumeSeasonNumber else null,
                                if (state.isTv) item.resumeEpisodeNumber else null,
                            )
                        }
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 340.dp)
                            .background(colors.bg),
                    ) {
                        if (hasBackdrop) {
                            AsyncImage(
                                model = viewModel.resolveImageUrl(item!!.backdrop),
                                contentDescription = item.title,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .matchParentSize()
                                    .graphicsLayer {
                                        val p = if (reducedMotion) 1f else entranceProgress.value
                                        alpha = p
                                    },
                            )
                            Box(
                                modifier = Modifier
                                    .matchParentSize()
                                    .background(
                                        Brush.horizontalGradient(
                                            0.0f to colors.bg.copy(alpha = 0.92f),
                                            0.45f to colors.bg.copy(alpha = 0.72f),
                                            0.80f to colors.bg.copy(alpha = 0.35f),
                                            1.0f to colors.bg.copy(alpha = 0.55f),
                                        ),
                                    ),
                            )
                            Box(
                                modifier = Modifier
                                    .matchParentSize()
                                    .background(
                                        Brush.verticalGradient(
                                            0.0f to colors.bg.copy(alpha = 0.45f),
                                            0.25f to Color.Transparent,
                                            0.72f to colors.bg.copy(alpha = 0.72f),
                                            1.0f to colors.bg,
                                        ),
                                    ),
                            )
                        }

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .statusBarsPadding()
                                .padding(
                                    start = desktopContentSidePad,
                                    end = desktopContentSidePad,
                                    top = 14.dp,
                                    bottom = 24.dp,
                                ),
                            verticalArrangement = Arrangement.spacedBy(20.dp),
                        ) {
                            // Top navigation row
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(38.dp)
                                        .pcPressScale(interactionSource = backInteraction, pressedScale = 0.93f)
                                        .clip(CircleShape)
                                        .background(colors.mediaChip)
                                        .border(0.5.dp, colors.mediaChipBorder, CircleShape)
                                        .pcHoverHighlight()
                                        .clickable(
                                            interactionSource = backInteraction,
                                            indication = ripple(),
                                            onClick = onBack,
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = navIcon,
                                        contentDescription = navDesc,
                                        tint = colors.onMedia,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                                Text(
                                    text = if (state.isTv) "TV show" else "Movie",
                                    color = if (hasBackdrop) colors.onMediaDim else colors.textDim,
                                    style = type.caption.copy(fontWeight = FontWeight.Medium),
                                )
                            }

                            // Poster + ClearLogo/Meta + Actions row
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(22.dp),
                                verticalAlignment = Alignment.Bottom,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(14.dp))
                                        .border(1.dp, colors.hairline, RoundedCornerShape(14.dp)),
                                ) {
                                    SeerrPoster(
                                        url = viewModel.resolveImageUrl(item?.poster),
                                        mediaType = state.mediaType,
                                        size = SeerrPosterSize.LG,
                                    )
                                }

                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    val displayTitle = item?.title?.takeIf { it.isNotBlank() }
                                        ?: if (state.loading) "Loading…" else "Untitled"
                                    WatchClearLogoTitle(
                                        title = displayTitle,
                                        logoUrl = viewModel.resolveImageUrl(item?.logoUrl),
                                        fallbackStyle = TextStyle(
                                            fontSize = 30.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            lineHeight = 35.sp,
                                            letterSpacing = (-0.4).sp,
                                        ),
                                        fallbackColor = if (hasBackdrop) colors.onMedia else colors.text,
                                        maxHeight = 76.dp,
                                        maxWidth = 340.dp,
                                        fallbackMaxLines = 2,
                                    )

                                    if (!item?.tagline.isNullOrBlank()) {
                                        Text(
                                            text = "“${item!!.tagline}”",
                                            color = if (hasBackdrop) colors.onMediaDim else colors.textDim,
                                            fontSize = 14.sp,
                                            lineHeight = 19.sp,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }

                                    if (metaLine.isNotEmpty()) {
                                        Text(
                                            text = metaLine,
                                            color = if (hasBackdrop) colors.onMediaDim else colors.textDim,
                                            style = TabularNumStyle.copy(fontSize = 13.5.sp, fontWeight = FontWeight.Medium),
                                        )
                                    }

                                    // Status + Genres + Quality pills
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        if (item != null) {
                                            SeerrStatusPill(status = item.status, showDot = true)
                                            item.genres.take(4).forEach { genre ->
                                                PcPill(label = genre, tone = PcTone.Dim)
                                            }
                                            mediaPills.forEach { pill ->
                                                val isHighlight = pill == "4K" || pill == "Dolby Vision" || pill == "HDR10+" || pill == "HDR10"
                                                Box(
                                                    modifier = Modifier
                                                        .clip(RoundedCornerShape(8.dp))
                                                        .background(colors.surface.copy(alpha = 0.88f))
                                                        .border(0.5.dp, colors.hairline, RoundedCornerShape(8.dp))
                                                        .padding(horizontal = 8.dp, vertical = 3.dp),
                                                ) {
                                                    Text(
                                                        text = pill,
                                                        color = if (isHighlight) colors.text else colors.textDim,
                                                        style = TabularNumStyle.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                                                        maxLines = 1,
                                                    )
                                                }
                                            }
                                        }
                                    }

                                    // Inline ratings pills
                                    if (item?.ratings != null) {
                                        SeerrRatingsStrip(
                                            ratings = item.ratings,
                                            horizontalPadding = 0.dp,
                                        )
                                    }

                                    // Compact desktop action buttons row (no full-bleed stretched buttons)
                                    if (item != null) {
                                        val showDownload = !state.isTv && (isAvailable || movieOfflineItem != null)
                                        val primaryTrailerUrl = item.trailerUrl?.takeIf { it.isNotBlank() }
                                            ?: item.trailers.firstOrNull()?.url?.takeIf { it.isNotBlank() }
                                        val watchedJfId = item.jellyfinItemId?.takeIf { it.isNotBlank() }
                                            ?: item.resumeJellyfinItemId?.takeIf { it.isNotBlank() && !state.isTv }
                                        val canToggleWatched = watchedJfId != null
                                        val canSearchSubtitles = !state.isTv && watchedJfId != null

                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalArrangement = Arrangement.spacedBy(8.dp),
                                            modifier = Modifier.padding(top = 4.dp),
                                        ) {
                                            if (canPlayOnPhone) {
                                                if (projectorPrimary) {
                                                    val activeTvName = tvState?.connectedDeviceName?.takeIf { it.isNotBlank() }
                                                        ?: tvState?.selectedDeviceName?.takeIf { sel ->
                                                            sel.isNotBlank() && tvState.availableDevices.any {
                                                                it.deviceName.equals(sel, ignoreCase = true)
                                                            }
                                                        }
                                                        ?: tvState?.availableDevices?.firstOrNull()?.deviceName?.takeIf { it.isNotBlank() }
                                                        ?: tvState?.projectorName?.takeIf { it.isNotBlank() }
                                                        ?: "Lumio Arc 7"
                                                    val tvResumable = !item.played &&
                                                        item.resumePositionTicks > SeerrHelpers.RESUME_THRESHOLD_TICKS
                                                    val tvPrimaryLabel = state.playOnTvStatus
                                                        ?: if (tvResumable) "Resume on $activeTvName" else "Play on $activeTvName"
                                                    val hasMultipleTvs = (tvState?.availableDevices?.size ?: 0) > 1
                                                    DetailPrimaryTvPlayButton(
                                                        label = tvPrimaryLabel,
                                                        sentStatus = state.playOnTvStatus != null,
                                                        busy = state.playingOnTv,
                                                        enabled = !state.loading,
                                                        showSwitcher = hasMultipleTvs,
                                                        onClick = {
                                                            smartCast.cast(forcePicker = false) { picked ->
                                                                viewModel.playOnTv(
                                                                    sessionId = picked?.sessionId,
                                                                    deviceName = picked?.deviceName,
                                                                )
                                                            }
                                                        },
                                                        onOpenPicker = {
                                                            smartCast.cast(forcePicker = true) { picked ->
                                                                viewModel.playOnTv(
                                                                    sessionId = picked?.sessionId,
                                                                    deviceName = picked?.deviceName,
                                                                )
                                                            }
                                                        },
                                                        modifier = Modifier.widthIn(min = 190.dp, max = 300.dp),
                                                    )
                                                    PcButton(
                                                        label = "Play here",
                                                        onClick = playOnPhoneAction,
                                                        variant = PcButtonVariant.Subtle,
                                                        icon = Icons.Rounded.PlayArrow,
                                                        enabled = !state.loading,
                                                        compact = true,
                                                    )
                                                } else {
                                                    val effectiveResumeTicks = SeerrHelpers.effectiveResumeTicks(
                                                        serverResumeTicks = item.resumePositionTicks,
                                                        serverPlayed = item.played,
                                                        offlineItem = movieOfflineItem,
                                                    )
                                                    val primaryPlayLabel = SeerrHelpers.formatPlayButtonLabel(
                                                        resumePositionTicks = effectiveResumeTicks,
                                                        isOffline = hasCompletedOffline,
                                                        episodeLabel = if (state.isTv) item.resumeEpisodeLabel else null,
                                                    )
                                                    PcButton(
                                                        label = primaryPlayLabel,
                                                        onClick = playOnPhoneAction,
                                                        variant = PcButtonVariant.Primary,
                                                        icon = Icons.Rounded.PlayArrow,
                                                        enabled = !state.loading,
                                                        compact = true,
                                                    )
                                                }
                                            }
                                            if (!state.isTv && state.canRequestMovie) {
                                                PcButton(
                                                    label = if (item.status == SeerrStatus.DELETED) "Request again" else "Request movie",
                                                    onClick = viewModel::requestMovie,
                                                    variant = PcButtonVariant.Primary,
                                                    icon = Icons.Rounded.Add,
                                                    busy = state.submitting,
                                                    enabled = !state.loading && !state.submitting,
                                                    compact = true,
                                                )
                                            }
                                            if (state.isTv && state.pickableSeasons.isNotEmpty()) {
                                                PcButton(
                                                    label = if (state.selectedSeasons.isNotEmpty()) {
                                                        "Request ${state.selectedSeasons.size} ${if (state.selectedSeasons.size == 1) "season" else "seasons"}"
                                                    } else {
                                                        "Request seasons"
                                                    },
                                                    onClick = viewModel::openSeasonSheet,
                                                    variant = if (canPlayOnPhone) PcButtonVariant.Subtle else PcButtonVariant.Primary,
                                                    icon = Icons.Rounded.Add,
                                                    busy = state.submitting,
                                                    enabled = !state.loading && !state.submitting,
                                                    compact = true,
                                                )
                                            }
                                            if (showDownload) {
                                                val dl = movieOfflineItem
                                                val dlBusy = state.enqueuingDownloadKey == "movie:${state.tmdbId}"
                                                val dlLabel = when (dl?.status) {
                                                    OfflineDownloadStatus.COMPLETED -> "Downloaded"
                                                    OfflineDownloadStatus.DOWNLOADING ->
                                                        if (dl.isTranscoding) "Encoding" else "${dl.progressPercent}%"
                                                    OfflineDownloadStatus.QUEUED ->
                                                        if (dl.isTranscoding) "Encoding" else "Queued"
                                                    OfflineDownloadStatus.PAUSED, OfflineDownloadStatus.FAILED -> "Resume"
                                                    null -> "Download"
                                                }
                                                val dlIcon = when (dl?.status) {
                                                    OfflineDownloadStatus.COMPLETED -> Icons.Rounded.OfflinePin
                                                    OfflineDownloadStatus.DOWNLOADING, OfflineDownloadStatus.QUEUED -> Icons.Rounded.Pause
                                                    OfflineDownloadStatus.PAUSED, OfflineDownloadStatus.FAILED, null -> Icons.Rounded.Download
                                                }
                                                PcButton(
                                                    label = dlLabel,
                                                    onClick = {
                                                        when (dl?.status) {
                                                            OfflineDownloadStatus.COMPLETED -> pendingDeleteOffline = dl
                                                            OfflineDownloadStatus.DOWNLOADING, OfflineDownloadStatus.QUEUED ->
                                                                viewModel.pauseOfflineDownload(dl.jellyfinItemId)
                                                            OfflineDownloadStatus.PAUSED, OfflineDownloadStatus.FAILED ->
                                                                viewModel.resumeOfflineDownload(dl.jellyfinItemId)
                                                            null -> pendingDownloadMovie = true
                                                        }
                                                    },
                                                    variant = PcButtonVariant.Subtle,
                                                    icon = dlIcon,
                                                    busy = dlBusy,
                                                    enabled = !dlBusy,
                                                    compact = true,
                                                )
                                            }
                                            if (primaryTrailerUrl != null) {
                                                PcButton(
                                                    label = "Trailer",
                                                    onClick = { openExternalUrl(primaryTrailerUrl) },
                                                    variant = PcButtonVariant.Subtle,
                                                    icon = Icons.Rounded.PlayCircleOutline,
                                                    compact = true,
                                                )
                                            }
                                            if (canToggleWatched) {
                                                PcButton(
                                                    label = if (item.played) "Watched" else "Mark watched",
                                                    onClick = viewModel::toggleWatched,
                                                    variant = PcButtonVariant.Subtle,
                                                    icon = if (item.played) Icons.Rounded.CheckCircle else Icons.Rounded.Check,
                                                    busy = state.togglingWatched,
                                                    enabled = !state.togglingWatched,
                                                    compact = true,
                                                )
                                            }
                                            if (canSearchSubtitles) {
                                                PcButton(
                                                    label = "Subtitles",
                                                    onClick = { viewModel.openSubtitleSearch(watchedJfId) },
                                                    variant = PcButtonVariant.Subtle,
                                                    icon = Icons.Rounded.Subtitles,
                                                    compact = true,
                                                )
                                            }
                                            if (state.playOnTvShowRemoteAction) {
                                                PcButton(
                                                    label = "Open TV Remote",
                                                    onClick = onOpenTvRemote,
                                                    variant = PcButtonVariant.Subtle,
                                                    icon = Icons.Rounded.Tv,
                                                    compact = true,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Error / notices strip
                if (!state.error.isNullOrBlank() || !state.tailscaleNotice.isNullOrBlank() || !state.playOnTvError.isNullOrBlank()) {
                    item(key = "desktop_banners") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = desktopContentSidePad, vertical = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (!state.error.isNullOrBlank()) {
                                PcErrorBanner(title = "Watch", message = state.error)
                            }
                            if (!state.tailscaleNotice.isNullOrBlank()) {
                                PcErrorBanner(
                                    title = "Tailscale required",
                                    message = state.tailscaleNotice,
                                    tone = PcTone.Warn,
                                    actionLabel = "Dismiss",
                                    onAction = viewModel::dismissTailscaleNotice,
                                )
                            }
                            if (!state.playOnTvError.isNullOrBlank()) {
                                PcErrorBanner(
                                    title = "Play on TV",
                                    message = state.playOnTvError,
                                    tone = PcTone.Warn,
                                )
                            }
                        }
                    }
                }

                // Desktop 2-Column Body: Left (Overview + Episodes + Cast + Recommended) | Right (Versions + Seasons + Collection + Details + Crew)
                item(key = "desktop_two_col_body") {
                    val showDetailSkeleton = state.loading && item?.cast.isNullOrEmpty() && item?.ratings == null
                    val overviewText = item?.overview?.trim().orEmpty()
                    val gdriveArchive = item?.gdriveArchive
                    val activeDownload = state.activeDownload
                    val activeSyncGroups = state.matchingSyncPlayGroups
                    val epData = state.currentSeasonEpisodes

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = desktopContentSidePad, vertical = 8.dp),
                    ) {
                        PcDesktopTwoColumnRow(
                            useTwoColumns = true,
                            leftWeight = 1.65f,
                            rightWeight = 1f,
                            horizontalGap = 20.dp,
                            verticalGap = 16.dp,
                            left = {
                                if (gdriveArchive != null && (gdriveArchive.archived || state.gdriveRestoreJobs.isNotEmpty())) {
                                    GDriveArchiveRestoreCard(
                                        archive = gdriveArchive,
                                        jobs = state.gdriveRestoreJobs,
                                        restoring = state.restoringFromGDrive,
                                        error = state.gdriveRestoreError,
                                        onRestoreAll = { viewModel.restoreFromGDrive() },
                                    )
                                }

                                if (activeDownload != null) {
                                    WatchActiveDownloadCard(download = activeDownload)
                                }

                                if (item != null && activeSyncGroups.isNotEmpty()) {
                                    activeSyncGroups.forEach { spGroup ->
                                        WatchTogetherJoinRow(
                                            group = spGroup,
                                            onClick = {
                                                val targetJfId = spGroup.nowPlayingItemId?.takeIf { it.isNotBlank() }
                                                    ?: item.resumeJellyfinItemId?.takeIf { it.isNotBlank() }
                                                    ?: item.jellyfinItemId?.takeIf { it.isNotBlank() }
                                                val localMatch = targetJfId?.let { offlineById[it] }?.takeIf { it.isCompleted }
                                                    ?: if (!state.isTv && movieOfflineItem?.isCompleted == true) movieOfflineItem else null
                                                val targetType = spGroup.nowPlayingMediaType?.takeIf { it.isNotBlank() }
                                                    ?: if (state.isTv && targetJfId != null && targetJfId != item.jellyfinItemId) "episode" else state.mediaType
                                                onJoinSyncPlay(
                                                    spGroup.groupId,
                                                    localMatch?.jellyfinItemId ?: targetJfId,
                                                    if (localMatch != null) null else item.id,
                                                    localMatch?.mediaType ?: targetType,
                                                    localMatch != null,
                                                )
                                            },
                                        )
                                    }
                                }

                                if (showDetailSkeleton) {
                                    SeerrDetailContentSkeleton()
                                } else if (overviewText.isNotEmpty()) {
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        PcSectionLabel(label = "Overview")
                                        PcCard(modifier = Modifier.fillMaxWidth()) {
                                            Text(
                                                text = overviewText,
                                                color = colors.textDim,
                                                fontSize = 14.sp,
                                                lineHeight = 22.sp,
                                            )
                                        }
                                    }
                                }

                                // Episodes Browser
                                if (state.isTv && state.browsableSeasons.isNotEmpty()) {
                                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                        PcSectionLabel(
                                            label = "Episodes",
                                            trailing = epData?.let { data ->
                                                {
                                                    val countLabel = if (data.availableCount > 0) {
                                                        "${data.availableCount} of ${data.totalCount} available"
                                                    } else {
                                                        "${data.totalCount} ${if (data.totalCount == 1) "episode" else "episodes"}"
                                                    }
                                                    Text(
                                                        text = countLabel,
                                                        color = colors.textFaint,
                                                        style = TabularNumStyle.copy(fontSize = 12.sp),
                                                    )
                                                }
                                            },
                                        )
                                        val seasonRowState = rememberLazyListState()
                                        LazyRow(
                                            state = seasonRowState,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .pcHorizontalWheelScroll(seasonRowState),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            items(state.browsableSeasons, key = { "desk_ep_season:${it.seasonNumber}" }) { season ->
                                                val label = if (season.seasonNumber == 0) "Specials" else "Season ${season.seasonNumber}"
                                                SeerrFilterChip(
                                                    label = label,
                                                    count = season.episodeCount.takeIf { it > 0 },
                                                    selected = state.selectedEpisodeSeason == season.seasonNumber,
                                                    onClick = { viewModel.selectEpisodeSeason(season.seasonNumber) },
                                                )
                                            }
                                        }

                                        when {
                                            state.loadingEpisodes && epData == null -> SeerrEpisodesSkeleton()
                                            !state.episodesError.isNullOrBlank() && epData == null -> {
                                                PcErrorBanner(
                                                    title = "Episodes",
                                                    message = state.episodesError,
                                                    tone = PcTone.Warn,
                                                    actionLabel = "Retry",
                                                    onAction = viewModel::retrySeasonEpisodes,
                                                )
                                            }
                                            epData != null && epData.episodes.isNotEmpty() -> {
                                                PcListCard(modifier = Modifier.fillMaxWidth()) {
                                                    epData.episodes.forEachIndexed { idx, ep ->
                                                        val epOffline = ep.jellyfinItemId?.let { offlineById[it] }
                                                        WatchEpisodeRow(
                                                            episode = ep,
                                                            offlineItem = epOffline,
                                                            enqueuingDownload = ep.jellyfinItemId != null && state.enqueuingDownloadKey == ep.jellyfinItemId,
                                                            togglingWatched = ep.jellyfinItemId != null && state.busyEpisodeWatchedId == ep.jellyfinItemId,
                                                            resolveImageUrl = viewModel::resolveImageUrl,
                                                            playingOnTv = state.playingEpisodeId == ep.jellyfinItemId,
                                                            playEnabled = state.playingEpisodeId == null && !state.playingOnTv,
                                                            onPlayOnPhone = {
                                                                launchPhonePlayer(
                                                                    ep.jellyfinItemId,
                                                                    state.tmdbId,
                                                                    "episode",
                                                                    ep.seasonNumber,
                                                                    ep.episodeNumber,
                                                                )
                                                            },
                                                            onToggleWatched = { viewModel.toggleEpisodeWatched(ep) },
                                                            onDownloadAction = {
                                                                when (epOffline?.status) {
                                                                    OfflineDownloadStatus.COMPLETED -> pendingDeleteOffline = epOffline
                                                                    OfflineDownloadStatus.DOWNLOADING, OfflineDownloadStatus.QUEUED ->
                                                                        viewModel.pauseOfflineDownload(epOffline.jellyfinItemId)
                                                                    OfflineDownloadStatus.PAUSED, OfflineDownloadStatus.FAILED ->
                                                                        viewModel.resumeOfflineDownload(epOffline.jellyfinItemId)
                                                                    null -> pendingDownloadEpisode = ep
                                                                }
                                                            },
                                                            onPlayOnTv = { forcePicker ->
                                                                smartCast.castWithSyncPlay(forcePicker = forcePicker) { picked, withSyncPlay ->
                                                                    val matchingGroup = if (withSyncPlay) state.matchingSyncPlayGroups.firstOrNull()?.groupId else null
                                                                    viewModel.playEpisodeOnTv(
                                                                        episode = ep,
                                                                        sessionId = picked?.sessionId,
                                                                        deviceName = picked?.deviceName,
                                                                        startSyncPlay = withSyncPlay,
                                                                        syncPlayGroupId = matchingGroup,
                                                                    )
                                                                }
                                                            },
                                                        )
                                                        if (idx < epData.episodes.lastIndex) {
                                                            HorizontalDivider(
                                                                thickness = 0.5.dp,
                                                                color = colors.hairline,
                                                                modifier = Modifier.padding(horizontal = 14.dp),
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }

                                // Cast horizontal carousel
                                if (item != null && item.cast.isNotEmpty()) {
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        PcSectionLabel(label = "Cast")
                                        val castListState = rememberLazyListState()
                                        PcDesktopHorizontalCarousel(listState = castListState) {
                                            LazyRow(
                                                state = castListState,
                                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                            ) {
                                                items(item.cast, key = { "desk_cast:${it.id}" }) { member ->
                                                    SeerrCastCard(
                                                        member = member,
                                                        onClick = { onOpenPerson(member.id, member.name, member.profilePath) },
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }

                                // Recommendations horizontal carousel
                                if (item != null && item.recommendations.isNotEmpty()) {
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        PcSectionLabel(label = "Recommended")
                                        val recListState = rememberLazyListState()
                                        PcDesktopHorizontalCarousel(listState = recListState) {
                                            LazyRow(
                                                state = recListState,
                                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                            ) {
                                                items(
                                                    items = item.recommendations,
                                                    key = { "desk_rec:${it.mediaType}:${it.id}" },
                                                ) { rec ->
                                                    SeerrRecommendationCard(
                                                        item = rec,
                                                        onClick = {
                                                            if (!rec.isCollection) {
                                                                onOpenDetail(rec.mediaType, rec.id, rec)
                                                            }
                                                        },
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            },
                            right = {
                                // Multi-version selector
                                if (item != null && !state.isTv && item.mediaSources.size > 1) {
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        PcSectionLabel(label = "Version")
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            item.mediaSources.forEach { src ->
                                                val selected = src.id == (state.selectedMediaSourceId ?: item.mediaSources.first().id)
                                                val chipInteraction = remember { MutableInteractionSource() }
                                                Box(
                                                    modifier = Modifier
                                                        .pcPressScale(interactionSource = chipInteraction, pressedScale = 0.96f)
                                                        .clip(RoundedCornerShape(10.dp))
                                                        .background(if (selected) colors.accentSoft else colors.surface)
                                                        .border(
                                                            width = 0.5.dp,
                                                            color = if (selected) colors.accent else colors.hairline,
                                                            shape = RoundedCornerShape(10.dp),
                                                        )
                                                        .pcHoverHighlight(interactionSource = chipInteraction)
                                                        .clickable(
                                                            interactionSource = chipInteraction,
                                                            indication = ripple(),
                                                        ) { viewModel.selectMediaSource(src.id) }
                                                        .padding(horizontal = 11.dp, vertical = 7.dp),
                                                ) {
                                                    Text(
                                                        text = src.label.ifBlank { src.name },
                                                        color = if (selected) colors.accent else colors.text,
                                                        style = TabularNumStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                                        maxLines = 1,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }

                                // TV Seasons request list
                                if (state.isTv && item != null && item.seasons.isNotEmpty()) {
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        PcSectionLabel(
                                            label = "Seasons (${item.seasons.size})",
                                            trailing = if (state.pickableSeasons.size > 1) {
                                                {
                                                    Text(
                                                        text = if (state.allPickableSeasonsSelected) "Clear" else "Select all",
                                                        color = colors.accent,
                                                        fontSize = 13.sp,
                                                        fontWeight = FontWeight.Medium,
                                                        modifier = Modifier
                                                            .clip(RoundedCornerShape(6.dp))
                                                            .pcHoverHighlight()
                                                            .clickable(onClick = viewModel::toggleAllSeasons)
                                                            .padding(horizontal = 4.dp, vertical = 2.dp),
                                                    )
                                                }
                                            } else {
                                                null
                                            },
                                        )
                                        PcListCard(modifier = Modifier.fillMaxWidth()) {
                                            item.seasons.forEachIndexed { idx, season ->
                                                val locked = !SeerrHelpers.isRequestableSeason(season.status)
                                                val checked = season.seasonNumber in state.selectedSeasons
                                                val sub = buildList {
                                                    if (season.episodeCount > 0) add("${season.episodeCount} eps")
                                                    season.airDate?.take(4)?.takeIf { it.all(Char::isDigit) }?.let { add(it) }
                                                }.joinToString(" · ").takeIf { it.isNotEmpty() }

                                                PcListRow(
                                                    title = season.name.ifBlank { "Season ${season.seasonNumber}" },
                                                    subtitle = sub,
                                                    showChevron = false,
                                                    showDivider = idx < item.seasons.lastIndex,
                                                    onClick = if (locked) null else {
                                                        { viewModel.toggleSeason(season.seasonNumber) }
                                                    },
                                                    trailingContent = {
                                                        if (locked) {
                                                            SeerrStatusPill(status = season.status)
                                                        } else {
                                                            Row(
                                                                verticalAlignment = Alignment.CenterVertically,
                                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                            ) {
                                                                SeerrStatusPill(status = season.status)
                                                                Icon(
                                                                    imageVector = if (checked) Icons.Rounded.CheckBox else Icons.Rounded.CheckBoxOutlineBlank,
                                                                    contentDescription = null,
                                                                    tint = if (checked) colors.accent else colors.textFaint,
                                                                    modifier = Modifier.size(22.dp),
                                                                )
                                                            }
                                                        }
                                                    },
                                                )
                                            }
                                        }
                                    }
                                }

                                // Collection
                                if (item?.collection != null) {
                                    val colRef = item.collection
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        PcSectionLabel(label = "Collection")
                                        PcCard(
                                            onClick = { viewModel.openCollection(colRef) },
                                            contentPadding = PaddingValues(12.dp),
                                        ) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                            ) {
                                                SeerrPoster(
                                                    url = colRef.poster,
                                                    mediaType = "collection",
                                                    size = SeerrPosterSize.SM,
                                                )
                                                Column(
                                                    modifier = Modifier.weight(1f),
                                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                                ) {
                                                    Text(
                                                        text = colRef.name,
                                                        color = colors.text,
                                                        fontSize = 14.5.sp,
                                                        fontWeight = FontWeight.SemiBold,
                                                        maxLines = 2,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                    Text(
                                                        text = "View collection & request missing",
                                                        color = colors.textFaint,
                                                        fontSize = 12.sp,
                                                    )
                                                }
                                                Icon(
                                                    imageVector = Icons.Rounded.ChevronRight,
                                                    contentDescription = null,
                                                    tint = colors.textFaint,
                                                    modifier = Modifier.size(20.dp),
                                                )
                                            }
                                        }
                                    }
                                }

                                // Details KV card
                                if (kvRows.isNotEmpty()) {
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        PcSectionLabel(label = "Details")
                                        PcCard(modifier = Modifier.fillMaxWidth()) {
                                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                                kvRows.forEachIndexed { idx, row ->
                                                    Row(
                                                        modifier = Modifier.fillMaxWidth(),
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.SpaceBetween,
                                                    ) {
                                                        Text(
                                                            text = row.label,
                                                            color = colors.textFaint,
                                                            fontSize = 13.sp,
                                                            fontWeight = FontWeight.Medium,
                                                        )
                                                        Spacer(modifier = Modifier.width(12.dp))
                                                        if (row.url != null) {
                                                            Text(
                                                                text = row.value,
                                                                color = colors.accent,
                                                                fontSize = 13.sp,
                                                                fontFamily = FontFamily.Monospace,
                                                                modifier = Modifier
                                                                    .clip(RoundedCornerShape(6.dp))
                                                                    .pcHoverHighlight()
                                                                    .clickable { openExternalUrl(row.url) }
                                                                    .padding(horizontal = 4.dp, vertical = 2.dp),
                                                            )
                                                        } else {
                                                            Text(
                                                                text = row.value,
                                                                color = colors.text,
                                                                style = TabularNumStyle.copy(
                                                                    fontSize = 13.sp,
                                                                    fontWeight = FontWeight.Medium,
                                                                ),
                                                                maxLines = 2,
                                                                overflow = TextOverflow.Ellipsis,
                                                            )
                                                        }
                                                    }
                                                    if (idx < kvRows.lastIndex) {
                                                        HorizontalDivider(thickness = 0.5.dp, color = colors.hairline)
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }

                                // Existing requests
                                if (item != null && item.requests.isNotEmpty()) {
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        PcSectionLabel(label = "Requests")
                                        PcCard(contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
                                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                                item.requests.take(3).forEach { req ->
                                                    val line = buildString {
                                                        append("Requested")
                                                        if (req.requestedBy.isNotBlank()) append(" by ${req.requestedBy}")
                                                        if (req.seasons.isNotEmpty()) {
                                                            append(" · ")
                                                            append(req.seasons.joinToString(", ") { "S$it" })
                                                        }
                                                        val age = SeerrHelpers.formatIsoAge(req.createdAt)
                                                        if (age.isNotBlank()) append(" · $age")
                                                    }
                                                    Row(
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                    ) {
                                                        Icon(
                                                            imageVector = Icons.Rounded.Schedule,
                                                            contentDescription = null,
                                                            tint = colors.textFaint,
                                                            modifier = Modifier.size(15.dp),
                                                        )
                                                        Text(
                                                            text = line,
                                                            color = colors.textDim,
                                                            style = TabularNumStyle.copy(fontSize = 12.5.sp),
                                                            maxLines = 2,
                                                            overflow = TextOverflow.Ellipsis,
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }

                                // Crew
                                if (item != null && item.crew.isNotEmpty()) {
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        PcSectionLabel(label = "Crew")
                                        PcListCard(modifier = Modifier.fillMaxWidth()) {
                                            item.crew.forEachIndexed { idx, crew ->
                                                PcListRow(
                                                    title = crew.name,
                                                    subtitle = crew.job,
                                                    showChevron = true,
                                                    showDivider = idx < item.crew.lastIndex,
                                                    leading = {
                                                        SeerrPersonAvatar(url = crew.profilePath, size = 36.dp)
                                                    },
                                                    onClick = { onOpenPerson(crew.id, crew.name, crew.profilePath) },
                                                )
                                            }
                                        }
                                    }
                                }
                            },
                        )
                    }
                }
            } else {
            // Top backdrop or plain top bar (Compact phone + Medium + Split-pane inspector)
            item(key = "header") {
                val backInteraction = remember { MutableInteractionSource() }
                if (hasBackdrop) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(216.dp)
                            .clip(RoundedCornerShape(0.dp))
                            .background(colors.surfaceRaised),
                    ) {
                        AsyncImage(
                            model = viewModel.resolveImageUrl(item!!.backdrop),
                            contentDescription = item.title,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    val p = if (reducedMotion) 1f else entranceProgress.value
                                    alpha = p
                                    val s = 1f + (1f - p) * 0.03f
                                    scaleX = s
                                    scaleY = s
                                },
                        )
                        Box(
                            modifier = Modifier
                                .statusBarsPadding()
                                .padding(start = 18.dp, top = 12.dp)
                                .size(38.dp)
                                .pcPressScale(interactionSource = backInteraction, pressedScale = 0.93f)
                                .clip(CircleShape)
                                .background(colors.mediaChip)
                                .border(0.5.dp, colors.mediaChipBorder, CircleShape)
                                .pcHoverHighlight()
                                .clickable(
                                    interactionSource = backInteraction,
                                    indication = ripple(),
                                    onClick = onBack,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = navIcon,
                                contentDescription = navDesc,
                                tint = colors.onMedia,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                        if (embeddedInPane && onExpandFullScreen != null) {
                            val expandInteraction = remember { MutableInteractionSource() }
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .statusBarsPadding()
                                    .padding(end = 18.dp, top = 12.dp)
                                    .size(38.dp)
                                    .pcPressScale(interactionSource = expandInteraction, pressedScale = 0.93f)
                                    .clip(CircleShape)
                                    .background(colors.mediaChip)
                                    .border(0.5.dp, colors.mediaChipBorder, CircleShape)
                                    .pcHoverHighlight()
                                    .clickable(
                                        interactionSource = expandInteraction,
                                        indication = ripple(),
                                        onClick = onExpandFullScreen,
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.OpenInFull,
                                    contentDescription = "Open full screen",
                                    tint = colors.onMedia,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .statusBarsPadding()
                            .padding(horizontal = 4.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .pcPressScale(interactionSource = backInteraction, pressedScale = 0.93f)
                                .clip(CircleShape)
                                .pcHoverHighlight()
                                .clickable(
                                    interactionSource = backInteraction,
                                    indication = ripple(),
                                    onClick = onBack,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = navIcon,
                                contentDescription = navDesc,
                                tint = colors.text,
                                modifier = Modifier.size(24.dp),
                            )
                        }
                        Text(
                            text = if (state.isTv) "TV show" else "Movie",
                            color = colors.textDim,
                            style = type.body.copy(fontWeight = FontWeight.Medium),
                            modifier = Modifier.weight(1f),
                        )
                        if (embeddedInPane && onExpandFullScreen != null) {
                            val expandInteraction = remember { MutableInteractionSource() }
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .pcPressScale(interactionSource = expandInteraction, pressedScale = 0.93f)
                                    .clip(CircleShape)
                                    .pcHoverHighlight()
                                    .clickable(
                                        interactionSource = expandInteraction,
                                        indication = ripple(),
                                        onClick = onExpandFullScreen,
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.OpenInFull,
                                    contentDescription = "Open full screen",
                                    tint = colors.textDim,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                    }
                }
            }

            if (!state.error.isNullOrBlank()) {
                item(key = "error") {
                    Box(modifier = Modifier.padding(horizontal = 18.dp, vertical = 6.dp)) {
                        PcErrorBanner(title = "Watch", message = state.error)
                    }
                }
            }

            // Hero Poster + Title + Status
            item(key = "hero") {
                val overlapOffset = if (hasBackdrop) (-28).dp else 0.dp
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .offset(y = overlapOffset)
                        .graphicsLayer {
                            val p = if (reducedMotion) 1f else entranceProgress.value
                            alpha = p
                            translationY = (1f - p) * heroSlidePx
                        }
                        .padding(horizontal = 18.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .then(
                                if (hasBackdrop) {
                                    Modifier.border(3.dp, colors.bg, RoundedCornerShape(14.dp))
                                } else {
                                    Modifier
                                },
                            ),
                    ) {
                        SeerrPoster(
                            url = viewModel.resolveImageUrl(item?.poster),
                            mediaType = state.mediaType,
                            size = SeerrPosterSize.LG,
                        )
                    }
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(top = if (hasBackdrop) 34.dp else 4.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val displayTitle = item?.title?.takeIf { it.isNotBlank() }
                            ?: if (state.loading) "Loading…" else "Untitled"
                        WatchClearLogoTitle(
                            title = displayTitle,
                            logoUrl = viewModel.resolveImageUrl(item?.logoUrl),
                            fallbackStyle = TextStyle(
                                fontSize = 22.sp,
                                fontWeight = FontWeight.SemiBold,
                                lineHeight = 27.sp,
                                letterSpacing = (-0.3).sp,
                            ),
                            fallbackColor = colors.text,
                            maxHeight = 56.dp,
                            maxWidth = 220.dp,
                            fallbackMaxLines = 3,
                        )
                        val showOriginal = !item?.originalTitle.isNullOrBlank() &&
                            !item!!.originalTitle.equals(item.title, ignoreCase = true)
                        if (showOriginal) {
                            Text(
                                text = item!!.originalTitle!!,
                                color = colors.textFaint,
                                fontSize = 12.5.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (metaLine.isNotEmpty()) {
                            Text(
                                text = metaLine,
                                color = colors.textDim,
                                style = TabularNumStyle.copy(fontSize = 13.sp),
                            )
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            PcPill(
                                label = if (state.isTv) "TV" else "Movie",
                                tone = PcTone.Faint,
                            )
                            if (item != null) {
                                SeerrStatusPill(status = item.status, showDot = true)
                                val archive = item.gdriveArchive
                                if (archive != null && archive.archived) {
                                    val szLabel = if (archive.totalSizeBytes > 0L) {
                                        " (${WatchOfflineHelpers.formatBytes(archive.totalSizeBytes)})"
                                    } else {
                                        ""
                                    }
                                    PcPill(
                                        label = "Archived on Google Drive$szLabel",
                                        tone = PcTone.Warn,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Tagline
            if (!item?.tagline.isNullOrBlank()) {
                item(key = "tagline") {
                    Text(
                        text = "“${item!!.tagline}”",
                        color = colors.textDim,
                        fontSize = 13.5.sp,
                        lineHeight = 19.sp,
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 4.dp),
                    )
                }
            }

            // Ratings Strip
            if (item?.ratings != null) {
                item(key = "ratings") {
                    SeerrRatingsStrip(
                        ratings = item.ratings,
                        modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
                    )
                }
            }

            // Media Quality, Codec & HDR technical badges (for Jellyfin library items)
            val mediaPills = SeerrHelpers.mediaBadgePills(item?.mediaBadges)
            if (mediaPills.isNotEmpty()) {
                item(key = "media_badges") {
                    FlowRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        mediaPills.forEach { pill ->
                            val isHighlight = pill == "4K" || pill == "Dolby Vision" || pill == "HDR10+" || pill == "HDR10"
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(colors.surface)
                                    .border(0.5.dp, colors.hairline, RoundedCornerShape(8.dp))
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    text = pill,
                                    color = if (isHighlight) colors.text else colors.textDim,
                                    style = TabularNumStyle.copy(
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.Medium,
                                    ),
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }

            // Multi-Version (MediaSources) Picker when Jellyfin has multiple files for this title
            if (item != null && !state.isTv && item.mediaSources.size > 1) {
                item(key = "media_versions") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(modifier = Modifier.padding(horizontal = 18.dp)) {
                            PcSectionLabel(label = "Version")
                        }
                        val seasonChipState = rememberLazyListState()
                        LazyRow(
                            state = seasonChipState,
                            modifier = Modifier
                                .fillMaxWidth()
                                .pcHorizontalWheelScroll(seasonChipState),
                            contentPadding = PaddingValues(horizontal = 18.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(item.mediaSources, key = { "ms:${it.id}" }) { src ->
                                val selected = src.id == (state.selectedMediaSourceId ?: item.mediaSources.first().id)
                                val chipInteraction = remember { MutableInteractionSource() }
                                val chipBg by animateColorAsState(
                                    targetValue = if (selected) colors.accentSoft else colors.surface,
                                    animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                                    label = "mediaVerBg",
                                )
                                val chipBorder by animateColorAsState(
                                    targetValue = if (selected) colors.accent else colors.hairline,
                                    animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                                    label = "mediaVerBorder",
                                )
                                val chipText by animateColorAsState(
                                    targetValue = if (selected) colors.accent else colors.text,
                                    animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                                    label = "mediaVerText",
                                )
                                Box(
                                    modifier = Modifier
                                        .pcPressScale(interactionSource = chipInteraction, pressedScale = 0.96f)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(chipBg)
                                        .border(
                                            width = 0.5.dp,
                                            color = chipBorder,
                                            shape = RoundedCornerShape(10.dp),
                                        )
                                        .clickable(
                                            interactionSource = chipInteraction,
                                            indication = ripple(),
                                        ) { viewModel.selectMediaSource(src.id) }
                                        .padding(horizontal = 11.dp, vertical = 7.dp),
                                ) {
                                    Text(
                                        text = src.label.ifBlank { src.name },
                                        color = chipText,
                                        style = TabularNumStyle.copy(
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Medium,
                                        ),
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Google Drive Archive Restore card (1-tap restore to HDD with live progress)
            val gdriveArchive = item?.gdriveArchive
            if (gdriveArchive != null && (gdriveArchive.archived || state.gdriveRestoreJobs.isNotEmpty())) {
                item(key = "gdrive_archive") {
                    Box(modifier = Modifier.padding(horizontal = 18.dp, vertical = 6.dp)) {
                        GDriveArchiveRestoreCard(
                            archive = gdriveArchive,
                            jobs = state.gdriveRestoreJobs,
                            restoring = state.restoringFromGDrive,
                            error = state.gdriveRestoreError,
                            onRestoreAll = { viewModel.restoreFromGDrive() },
                        )
                    }
                }
            }

            // Actions: Single Smart Primary Row + Flat Secondary Icon Strip
            if (item != null) {
                item(key = "actions") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val isAvailable = item.status == SeerrStatus.AVAILABLE || item.status == SeerrStatus.PARTIAL
                        val hasCompletedOffline = movieOfflineItem?.isCompleted == true
                        val canPlayOnPhone = isAvailable || hasCompletedOffline
                        val projectorPrimary = isAvailable && tvRemoteViewModel != null

                        val playOnPhoneAction: () -> Unit = {
                            val targetJfId = when {
                                hasCompletedOffline && !state.isTv -> movieOfflineItem?.jellyfinItemId
                                !item.resumeJellyfinItemId.isNullOrBlank() -> item.resumeJellyfinItemId
                                hasCompletedOffline -> movieOfflineItem?.jellyfinItemId
                                else -> null
                            }
                            val targetMediaType = if (state.isTv && !item.resumeJellyfinItemId.isNullOrBlank()) {
                                "episode"
                            } else {
                                state.mediaType
                            }
                            launchPhonePlayer(
                                targetJfId,
                                item.id,
                                targetMediaType,
                                if (state.isTv) item.resumeSeasonNumber else null,
                                if (state.isTv) item.resumeEpisodeNumber else null,
                            )
                        }

                        if (!state.tailscaleNotice.isNullOrBlank()) {
                            PcErrorBanner(
                                title = "Tailscale required",
                                message = state.tailscaleNotice,
                                tone = PcTone.Warn,
                                actionLabel = "Dismiss",
                                onAction = viewModel::dismissTailscaleNotice,
                            )
                        }

                        if (canPlayOnPhone) {
                            if (projectorPrimary) {
                                val activeTvName = tvState?.connectedDeviceName?.takeIf { it.isNotBlank() }
                                    ?: tvState?.selectedDeviceName?.takeIf { sel ->
                                        sel.isNotBlank() && tvState.availableDevices.any {
                                            it.deviceName.equals(sel, ignoreCase = true)
                                        }
                                    }
                                    ?: tvState?.availableDevices?.firstOrNull()?.deviceName?.takeIf { it.isNotBlank() }
                                    ?: tvState?.projectorName?.takeIf { it.isNotBlank() }
                                    ?: "Lumio Arc 7"
                                val tvResumable = !item.played &&
                                    item.resumePositionTicks > SeerrHelpers.RESUME_THRESHOLD_TICKS
                                val tvPrimaryLabel = state.playOnTvStatus
                                    ?: if (tvResumable) "Resume on $activeTvName" else "Play on $activeTvName"
                                val hasMultipleTvs = (tvState?.availableDevices?.size ?: 0) > 1

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    DetailPrimaryTvPlayButton(
                                        label = tvPrimaryLabel,
                                        sentStatus = state.playOnTvStatus != null,
                                        busy = state.playingOnTv,
                                        enabled = !state.loading,
                                        showSwitcher = hasMultipleTvs,
                                        onClick = {
                                            smartCast.cast(forcePicker = false) { picked ->
                                                viewModel.playOnTv(
                                                    sessionId = picked?.sessionId,
                                                    deviceName = picked?.deviceName,
                                                )
                                            }
                                        },
                                        onOpenPicker = {
                                            smartCast.cast(forcePicker = true) { picked ->
                                                viewModel.playOnTv(
                                                    sessionId = picked?.sessionId,
                                                    deviceName = picked?.deviceName,
                                                )
                                            }
                                        },
                                        modifier = Modifier.weight(1f),
                                    )
                                    val phoneBtnInteraction = remember { MutableInteractionSource() }
                                    Box(
                                        modifier = Modifier
                                            .size(48.dp)
                                            .pcPressScale(
                                                interactionSource = phoneBtnInteraction,
                                                pressedScale = 0.94f,
                                                enabled = !state.loading,
                                            )
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(colors.surface)
                                            .border(0.5.dp, colors.hairline, RoundedCornerShape(12.dp))
                                            .pcHoverHighlight(enabled = !state.loading)
                                            .clickable(
                                                enabled = !state.loading,
                                                role = Role.Button,
                                                interactionSource = phoneBtnInteraction,
                                                indication = ripple(),
                                                onClick = playOnPhoneAction,
                                            ),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Smartphone,
                                            contentDescription = "Play on phone",
                                            tint = colors.text,
                                            modifier = Modifier.size(21.dp),
                                        )
                                    }
                                }
                            } else {
                                val effectiveResumeTicks = SeerrHelpers.effectiveResumeTicks(
                                    serverResumeTicks = item.resumePositionTicks,
                                    serverPlayed = item.played,
                                    offlineItem = movieOfflineItem,
                                )
                                val primaryPlayLabel = SeerrHelpers.formatPlayButtonLabel(
                                    resumePositionTicks = effectiveResumeTicks,
                                    isOffline = hasCompletedOffline,
                                    episodeLabel = if (state.isTv) item.resumeEpisodeLabel else null,
                                )
                                PcButton(
                                    label = primaryPlayLabel,
                                    onClick = playOnPhoneAction,
                                    variant = PcButtonVariant.Primary,
                                    icon = Icons.Rounded.PlayArrow,
                                    enabled = !state.loading,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }

                            val activeSyncGroups = state.matchingSyncPlayGroups
                            if (activeSyncGroups.isNotEmpty()) {
                                activeSyncGroups.forEach { spGroup ->
                                    WatchTogetherJoinRow(
                                        group = spGroup,
                                        onClick = {
                                            val targetJfId = spGroup.nowPlayingItemId?.takeIf { it.isNotBlank() }
                                                ?: item.resumeJellyfinItemId?.takeIf { it.isNotBlank() }
                                                ?: item.jellyfinItemId?.takeIf { it.isNotBlank() }
                                            val localMatch = targetJfId?.let { offlineById[it] }?.takeIf { it.isCompleted }
                                                ?: if (!state.isTv && movieOfflineItem?.isCompleted == true) movieOfflineItem else null
                                            val targetType = spGroup.nowPlayingMediaType?.takeIf { it.isNotBlank() }
                                                ?: if (state.isTv && targetJfId != null && targetJfId != item.jellyfinItemId) "episode" else state.mediaType
                                            onJoinSyncPlay(
                                                spGroup.groupId,
                                                localMatch?.jellyfinItemId ?: targetJfId,
                                                if (localMatch != null) null else item.id,
                                                localMatch?.mediaType ?: targetType,
                                                localMatch != null,
                                            )
                                        },
                                    )
                                }
                            }

                            if (state.playOnTvShowRemoteAction) {
                                PcButton(
                                    label = "Open TV Remote",
                                    onClick = onOpenTvRemote,
                                    variant = PcButtonVariant.Subtle,
                                    icon = Icons.Rounded.Tv,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }

                        if (!state.isTv && state.canRequestMovie) {
                            PcButton(
                                label = if (item.status == SeerrStatus.DELETED) {
                                    "Request again"
                                } else {
                                    "Request movie"
                                },
                                onClick = viewModel::requestMovie,
                                variant = PcButtonVariant.Primary,
                                icon = Icons.Rounded.Add,
                                busy = state.submitting,
                                enabled = !state.loading && !state.submitting,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        if (state.isTv && state.pickableSeasons.isNotEmpty()) {
                            PcButton(
                                label = if (state.selectedSeasons.isNotEmpty()) {
                                    "Request ${state.selectedSeasons.size} ${if (state.selectedSeasons.size == 1) "season" else "seasons"}"
                                } else {
                                    "Choose seasons to request"
                                },
                                onClick = viewModel::openSeasonSheet,
                                variant = if (canPlayOnPhone) PcButtonVariant.Subtle else PcButtonVariant.Primary,
                                icon = Icons.Rounded.Add,
                                busy = state.submitting,
                                enabled = !state.loading && !state.submitting,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }

                        // Flat Netflix-style secondary icon+label strip (no pill boxes)
                        val showDownload = !state.isTv && (isAvailable || movieOfflineItem != null)
                        val primaryTrailerUrl = item.trailerUrl?.takeIf { it.isNotBlank() }
                            ?: item.trailers.firstOrNull()?.url?.takeIf { it.isNotBlank() }
                        val watchedJfId = item.jellyfinItemId?.takeIf { it.isNotBlank() }
                            ?: item.resumeJellyfinItemId?.takeIf { it.isNotBlank() && !state.isTv }
                        val canToggleWatched = watchedJfId != null
                        val canSearchSubtitles = !state.isTv && watchedJfId != null

                        if (showDownload || primaryTrailerUrl != null || canToggleWatched || canSearchSubtitles) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 2.dp),
                                horizontalArrangement = Arrangement.SpaceEvenly,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (showDownload) {
                                    val dl = movieOfflineItem
                                    val dlBusy = state.enqueuingDownloadKey == "movie:${state.tmdbId}"
                                    val dlLabel = when (dl?.status) {
                                        OfflineDownloadStatus.COMPLETED -> "Downloaded"
                                        OfflineDownloadStatus.DOWNLOADING ->
                                            if (dl.isTranscoding) "Encoding" else "${dl.progressPercent}%"
                                        OfflineDownloadStatus.QUEUED ->
                                            if (dl.isTranscoding) "Encoding" else "Queued"
                                        OfflineDownloadStatus.PAUSED, OfflineDownloadStatus.FAILED -> "Resume"
                                        null -> "Download"
                                    }
                                    val dlIcon = when (dl?.status) {
                                        OfflineDownloadStatus.COMPLETED -> Icons.Rounded.OfflinePin
                                        OfflineDownloadStatus.DOWNLOADING, OfflineDownloadStatus.QUEUED -> Icons.Rounded.Pause
                                        OfflineDownloadStatus.PAUSED, OfflineDownloadStatus.FAILED, null -> Icons.Rounded.Download
                                    }
                                    val dlActive = dl?.status == OfflineDownloadStatus.COMPLETED ||
                                        dl?.status == OfflineDownloadStatus.DOWNLOADING ||
                                        dl?.status == OfflineDownloadStatus.QUEUED
                                    val dlProgress = if (dl?.status == OfflineDownloadStatus.DOWNLOADING) {
                                        dl.progressFraction
                                    } else {
                                        null
                                    }
                                    val dlClick: () -> Unit = when (dl?.status) {
                                        OfflineDownloadStatus.COMPLETED -> {
                                            { pendingDeleteOffline = dl }
                                        }
                                        OfflineDownloadStatus.DOWNLOADING, OfflineDownloadStatus.QUEUED -> {
                                            { viewModel.pauseOfflineDownload(dl.jellyfinItemId) }
                                        }
                                        OfflineDownloadStatus.PAUSED, OfflineDownloadStatus.FAILED -> {
                                            { viewModel.resumeOfflineDownload(dl.jellyfinItemId) }
                                        }
                                        null -> {
                                            { pendingDownloadMovie = true }
                                        }
                                    }
                                    DetailActionStripItem(
                                        label = dlLabel,
                                        icon = dlIcon,
                                        active = dlActive,
                                        busy = dlBusy,
                                        progressFraction = dlProgress,
                                        enabled = !dlBusy,
                                        onClick = dlClick,
                                        modifier = Modifier.weight(1f),
                                    )
                                }

                                if (primaryTrailerUrl != null) {
                                    DetailActionStripItem(
                                        label = "Trailer",
                                        icon = Icons.Rounded.PlayCircleOutline,
                                        onClick = { openExternalUrl(primaryTrailerUrl) },
                                        modifier = Modifier.weight(1f),
                                    )
                                }

                                if (canToggleWatched) {
                                    DetailActionStripItem(
                                        label = "Watched",
                                        icon = if (item.played) Icons.Rounded.CheckCircle else Icons.Rounded.Check,
                                        active = item.played,
                                        busy = state.togglingWatched,
                                        enabled = !state.togglingWatched,
                                        mintPopFeedback = true,
                                        onClick = viewModel::toggleWatched,
                                        modifier = Modifier.weight(1f),
                                    )
                                }

                                if (canSearchSubtitles) {
                                    DetailActionStripItem(
                                        label = "Subtitles",
                                        icon = Icons.Rounded.Subtitles,
                                        onClick = { viewModel.openSubtitleSearch(watchedJfId) },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }

                        if (!state.playOnTvError.isNullOrBlank()) {
                            PcErrorBanner(
                                title = "Play on TV",
                                message = state.playOnTvError,
                                tone = PcTone.Warn,
                            )
                        }
                    }
                }
            }

            // Live Download Progress (when Radarr/Sonarr is actively downloading this title)
            val activeDownload = state.activeDownload
            if (activeDownload != null) {
                item(key = "active_download") {
                    Box(modifier = Modifier.padding(horizontal = 18.dp, vertical = 4.dp)) {
                        WatchActiveDownloadCard(download = activeDownload)
                    }
                }
            }

            // Existing requests note
            if (item != null && item.requests.isNotEmpty()) {
                item(key = "existing_requests") {
                    Box(modifier = Modifier.padding(horizontal = 18.dp, vertical = 4.dp)) {
                        PcCard(contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                item.requests.take(3).forEach { req ->
                                    val line = buildString {
                                        append("Requested")
                                        if (req.requestedBy.isNotBlank()) append(" by ${req.requestedBy}")
                                        if (req.seasons.isNotEmpty()) {
                                            append(" · ")
                                            append(req.seasons.joinToString(", ") { "S$it" })
                                        }
                                        val age = SeerrHelpers.formatIsoAge(req.createdAt)
                                        if (age.isNotBlank()) append(" · $age")
                                    }
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Schedule,
                                            contentDescription = null,
                                            tint = colors.textFaint,
                                            modifier = Modifier.size(15.dp),
                                        )
                                        Text(
                                            text = line,
                                            color = colors.textDim,
                                            style = TabularNumStyle.copy(fontSize = 12.5.sp),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Genres
            if (item != null && item.genres.isNotEmpty()) {
                item(key = "genres") {
                    FlowRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        item.genres.forEach { genre ->
                            PcPill(label = genre, tone = PcTone.Dim)
                        }
                    }
                }
            }

            // Skeleton-to-content crossfade for rich detail arrival & Overview
            val showDetailSkeleton = state.loading && item?.cast.isNullOrEmpty() && item?.ratings == null
            val overviewText = item?.overview?.trim().orEmpty()
            if (showDetailSkeleton || overviewText.isNotEmpty()) {
                item(key = "overview_or_skeleton") {
                    PcContentCrossfade(
                        targetState = showDetailSkeleton,
                        label = "seerrDetailOverviewCrossfade",
                    ) { isSkeleton ->
                        if (isSkeleton) {
                            SeerrDetailContentSkeleton(
                                modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp),
                            )
                        } else if (overviewText.isNotEmpty()) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 18.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                PcSectionLabel(label = "Overview")
                                PcCard(modifier = Modifier.fillMaxWidth()) {
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(
                                            text = overviewText,
                                            color = colors.textDim,
                                            fontSize = 14.sp,
                                            lineHeight = 21.sp,
                                            maxLines = if (state.overviewExpanded) Int.MAX_VALUE else 5,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (overviewText.length > 260) {
                                            Text(
                                                text = if (state.overviewExpanded) "Show less" else "Read more",
                                                color = colors.accent,
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.Medium,
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(6.dp))
                                                    .clickable(onClick = viewModel::toggleOverviewExpanded)
                                                    .padding(horizontal = 4.dp, vertical = 2.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // TV Episode Browser (Season selector pills + episode stills + progress + per-episode Play on TV)
            if (state.isTv && state.browsableSeasons.isNotEmpty()) {
                val epData = state.currentSeasonEpisodes
                item(key = "episodes_header") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(modifier = Modifier.padding(horizontal = 18.dp)) {
                            PcSectionLabel(
                                label = "Episodes",
                                trailing = epData?.let { data ->
                                    {
                                        val countLabel = if (data.availableCount > 0) {
                                            "${data.availableCount} of ${data.totalCount} available"
                                        } else {
                                            "${data.totalCount} ${if (data.totalCount == 1) "episode" else "episodes"}"
                                        }
                                        Text(
                                            text = countLabel,
                                            color = colors.textFaint,
                                            style = TabularNumStyle.copy(fontSize = 12.sp),
                                        )
                                    }
                                },
                            )
                        }
                        val seasonChipState = rememberLazyListState()
                        LazyRow(
                            state = seasonChipState,
                            modifier = Modifier
                                .fillMaxWidth()
                                .pcHorizontalWheelScroll(seasonChipState),
                            contentPadding = PaddingValues(horizontal = 18.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(state.browsableSeasons, key = { "ep_season:${it.seasonNumber}" }) { season ->
                                val label = if (season.seasonNumber == 0) {
                                    "Specials"
                                } else {
                                    "Season ${season.seasonNumber}"
                                }
                                SeerrFilterChip(
                                    label = label,
                                    count = season.episodeCount.takeIf { it > 0 },
                                    selected = state.selectedEpisodeSeason == season.seasonNumber,
                                    onClick = { viewModel.selectEpisodeSeason(season.seasonNumber) },
                                )
                            }
                        }
                    }
                }

                val episodesCrossfadeKey = when {
                    state.loadingEpisodes && epData == null -> "loading"
                    !state.episodesError.isNullOrBlank() && epData == null -> "error"
                    epData != null && epData.episodes.isNotEmpty() -> "season:${epData.seasonNumber}"
                    else -> "empty"
                }
                if (episodesCrossfadeKey != "empty") {
                    item(key = "episodes_content") {
                        PcContentCrossfade(
                            targetState = episodesCrossfadeKey,
                            label = "seerrEpisodesCrossfade",
                        ) { contentState ->
                            when {
                                contentState == "loading" -> {
                                    SeerrEpisodesSkeleton(
                                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp),
                                    )
                                }
                                contentState == "error" -> {
                                    Box(modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp)) {
                                        PcErrorBanner(
                                            title = "Episodes",
                                            message = state.episodesError,
                                            tone = PcTone.Warn,
                                            actionLabel = "Retry",
                                            onAction = viewModel::retrySeasonEpisodes,
                                        )
                                    }
                                }
                                epData != null && epData.episodes.isNotEmpty() -> {
                                    PcListCard(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 18.dp, vertical = 8.dp),
                                    ) {
                                        epData.episodes.forEachIndexed { idx, ep ->
                                            val epOffline = ep.jellyfinItemId?.let { offlineById[it] }
                                            WatchEpisodeRow(
                                                episode = ep,
                                                offlineItem = epOffline,
                                                enqueuingDownload = ep.jellyfinItemId != null && state.enqueuingDownloadKey == ep.jellyfinItemId,
                                                togglingWatched = ep.jellyfinItemId != null && state.busyEpisodeWatchedId == ep.jellyfinItemId,
                                                resolveImageUrl = viewModel::resolveImageUrl,
                                                playingOnTv = state.playingEpisodeId == ep.jellyfinItemId,
                                                playEnabled = state.playingEpisodeId == null && !state.playingOnTv,
                                                onPlayOnPhone = {
                                                    launchPhonePlayer(
                                                        ep.jellyfinItemId,
                                                        state.tmdbId,
                                                        "episode",
                                                        ep.seasonNumber,
                                                        ep.episodeNumber,
                                                    )
                                                },
                                                onToggleWatched = { viewModel.toggleEpisodeWatched(ep) },
                                                onDownloadAction = {
                                                    when (epOffline?.status) {
                                                        OfflineDownloadStatus.COMPLETED -> pendingDeleteOffline = epOffline
                                                        OfflineDownloadStatus.DOWNLOADING, OfflineDownloadStatus.QUEUED ->
                                                            viewModel.pauseOfflineDownload(epOffline.jellyfinItemId)
                                                        OfflineDownloadStatus.PAUSED, OfflineDownloadStatus.FAILED ->
                                                            viewModel.resumeOfflineDownload(epOffline.jellyfinItemId)
                                                        null -> pendingDownloadEpisode = ep
                                                    }
                                                },
                                                onPlayOnTv = { forcePicker ->
                                                    smartCast.castWithSyncPlay(forcePicker = forcePicker) { picked, withSyncPlay ->
                                                        val matchingGroup = if (withSyncPlay) state.matchingSyncPlayGroups.firstOrNull()?.groupId else null
                                                        viewModel.playEpisodeOnTv(
                                                            episode = ep,
                                                            sessionId = picked?.sessionId,
                                                            deviceName = picked?.deviceName,
                                                            startSyncPlay = withSyncPlay,
                                                            syncPlayGroupId = matchingGroup,
                                                        )
                                                    }
                                                },
                                            )
                                            if (idx < epData.episodes.lastIndex) {
                                                HorizontalDivider(
                                                    thickness = 0.5.dp,
                                                    color = colors.hairline,
                                                    modifier = Modifier.padding(horizontal = 14.dp),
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

            // TV Seasons section (inline selectable + modal sheet trigger)
            if (state.isTv && item != null && item.seasons.isNotEmpty()) {
                item(key = "seasons") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PcSectionLabel(
                            label = "Seasons (${item.seasons.size})",
                            trailing = if (state.pickableSeasons.size > 1) {
                                {
                                    Text(
                                        text = if (state.allPickableSeasonsSelected) "Clear" else "Select all",
                                        color = colors.accent,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .clickable(onClick = viewModel::toggleAllSeasons)
                                            .padding(horizontal = 4.dp, vertical = 2.dp),
                                    )
                                }
                            } else {
                                null
                            },
                        )

                        PcListCard(modifier = Modifier.fillMaxWidth()) {
                            item.seasons.forEachIndexed { idx, season ->
                                val locked = !SeerrHelpers.isRequestableSeason(season.status)
                                val checked = season.seasonNumber in state.selectedSeasons
                                val sub = buildList {
                                    if (season.episodeCount > 0) add("${season.episodeCount} eps")
                                    season.airDate?.take(4)?.takeIf { it.all(Char::isDigit) }?.let { add(it) }
                                }.joinToString(" · ").takeIf { it.isNotEmpty() }

                                PcListRow(
                                    title = season.name.ifBlank { "Season ${season.seasonNumber}" },
                                    subtitle = sub,
                                    showChevron = false,
                                    showDivider = idx < item.seasons.lastIndex,
                                    onClick = if (locked) null else {
                                        { viewModel.toggleSeason(season.seasonNumber) }
                                    },
                                    trailingContent = {
                                        if (locked) {
                                            SeerrStatusPill(status = season.status)
                                        } else {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                SeerrStatusPill(status = season.status)
                                                AnimatedContent(
                                                    targetState = checked,
                                                    transitionSpec = {
                                                        if (reducedMotion) {
                                                            EnterTransition.None togetherWith ExitTransition.None
                                                        } else {
                                                            (scaleIn(
                                                                initialScale = 0.78f,
                                                                animationSpec = PcMotion.springSnappy(),
                                                            ) + fadeIn(tween(PcMotion.FadeFast))) togetherWith
                                                                (scaleOut(
                                                                    targetScale = 0.82f,
                                                                    animationSpec = tween(100),
                                                                ) + fadeOut(tween(100)))
                                                        }
                                                    },
                                                    label = "seasonCheckbox",
                                                ) { isChecked ->
                                                    Icon(
                                                        imageVector = if (isChecked) {
                                                            Icons.Rounded.CheckBox
                                                        } else {
                                                            Icons.Rounded.CheckBoxOutlineBlank
                                                        },
                                                        contentDescription = null,
                                                        tint = if (isChecked) colors.accent else colors.textFaint,
                                                        modifier = Modifier.size(22.dp),
                                                    )
                                                }
                                            }
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }

            // Movie Collection section
            if (item?.collection != null) {
                val colRef = item.collection
                item(key = "collection") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PcSectionLabel(label = "Collection")
                        PcCard(
                            onClick = { viewModel.openCollection(colRef) },
                            contentPadding = PaddingValues(12.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                SeerrPoster(
                                    url = colRef.poster,
                                    mediaType = "collection",
                                    size = SeerrPosterSize.SM,
                                )
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = colRef.name,
                                        color = colors.text,
                                        fontSize = 15.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = "View collection & request missing",
                                        color = colors.textFaint,
                                        fontSize = 12.5.sp,
                                    )
                                }
                                Icon(
                                    imageVector = Icons.Rounded.ChevronRight,
                                    contentDescription = null,
                                    tint = colors.textFaint,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                    }
                }
            }

            // Cast horizontal row
            if (item != null && item.cast.isNotEmpty()) {
                item(key = "cast") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(modifier = Modifier.padding(horizontal = 18.dp)) {
                            PcSectionLabel(label = "Cast")
                        }
                        val castState = rememberLazyListState()
                        PcDesktopHorizontalCarousel(listState = castState) {
                            LazyRow(
                                state = castState,
                                contentPadding = PaddingValues(horizontal = 18.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                items(item.cast, key = { "cast:${it.id}" }) { member ->
                                    SeerrCastCard(
                                        member = member,
                                        onClick = { onOpenPerson(member.id, member.name, member.profilePath) },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Key Crew list
            if (item != null && item.crew.isNotEmpty()) {
                item(key = "crew") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PcSectionLabel(label = "Crew")
                        PcListCard(modifier = Modifier.fillMaxWidth()) {
                            item.crew.forEachIndexed { idx, crew ->
                                PcListRow(
                                    title = crew.name,
                                    subtitle = crew.job,
                                    showChevron = true,
                                    showDivider = idx < item.crew.lastIndex,
                                    leading = {
                                        SeerrPersonAvatar(url = crew.profilePath, size = 38.dp)
                                    },
                                    onClick = { onOpenPerson(crew.id, crew.name, crew.profilePath) },
                                )
                            }
                        }
                    }
                }
            }

            // Details KV card
            if (kvRows.isNotEmpty()) {
                item(key = "details_kv") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PcSectionLabel(label = "Details")
                        PcCard(modifier = Modifier.fillMaxWidth()) {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                kvRows.forEachIndexed { idx, row ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(
                                            text = row.label,
                                            color = colors.textFaint,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Medium,
                                        )
                                        Spacer(modifier = Modifier.width(16.dp))
                                        if (row.url != null) {
                                            Text(
                                                text = row.value,
                                                color = colors.accent,
                                                fontSize = 13.sp,
                                                fontFamily = FontFamily.Monospace,
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(6.dp))
                                                    .clickable { openExternalUrl(row.url) }
                                                    .padding(horizontal = 4.dp, vertical = 2.dp),
                                            )
                                        } else {
                                            Text(
                                                text = row.value,
                                                color = colors.text,
                                                style = TabularNumStyle.copy(
                                                    fontSize = 13.sp,
                                                    fontWeight = FontWeight.Medium,
                                                ),
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    if (idx < kvRows.lastIndex) {
                                        HorizontalDivider(thickness = 0.5.dp, color = colors.hairline)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Recommendations horizontal row
            if (item != null && item.recommendations.isNotEmpty()) {
                item(key = "recommendations") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(modifier = Modifier.padding(horizontal = 18.dp)) {
                            PcSectionLabel(label = "Recommended")
                        }
                        val recState = rememberLazyListState()
                        PcDesktopHorizontalCarousel(listState = recState) {
                            LazyRow(
                                state = recState,
                                contentPadding = PaddingValues(horizontal = 18.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                items(
                                    items = item.recommendations,
                                    key = { "rec:${it.mediaType}:${it.id}" },
                                ) { rec ->
                                    SeerrRecommendationCard(
                                        item = rec,
                                        onClick = {
                                            if (!rec.isCollection) {
                                                onOpenDetail(rec.mediaType, rec.id, rec)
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
        }

        // Subtle status-bar vignette over backdrop at rest, fading smoothly into solid bg scrim on scroll
        if (hasBackdrop && statusBarScrimAlpha < 0.99f) {
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .graphicsLayer { alpha = (1f - statusBarScrimAlpha).coerceIn(0f, 1f) },
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .windowInsetsTopHeight(WindowInsets.statusBars)
                        .background(
                            Brush.verticalGradient(
                                0.0f to Color.Black.copy(alpha = 0.55f),
                                1.0f to Color.Black.copy(alpha = 0.28f),
                            ),
                        ),
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(22.dp)
                        .background(
                            Brush.verticalGradient(
                                0.0f to Color.Black.copy(alpha = 0.28f),
                                1.0f to Color.Transparent,
                            ),
                        ),
                )
            }
        }

        if (statusBarScrimAlpha > 0.01f) {
            PcStatusBarScrim(
                color = colors.bg,
                fadeHeight = 22.dp,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .graphicsLayer { alpha = statusBarScrimAlpha },
            )
        }
    }

    // TV Season Picker ModalBottomSheet
    if (state.showSeasonSheet && item != null && state.isTv) {
        SeerrSeasonPickerSheet(
            title = item.title,
            seasons = item.seasons,
            selectedSeasons = state.selectedSeasons,
            allSelected = state.allPickableSeasonsSelected,
            pickableCount = state.pickableSeasons.size,
            submitting = state.submitting,
            onToggleSeason = viewModel::toggleSeason,
            onToggleAll = viewModel::toggleAllSeasons,
            onSubmit = viewModel::requestSelectedSeasons,
            onDismiss = viewModel::closeSeasonSheet,
        )
    }

    // Collection ModalBottomSheet
    SeerrCollectionSheet(
        state = state.collectionSheet,
        onRequestMovie = viewModel::requestCollectionMovie,
        onRequestAllMissing = viewModel::requestAllMissingInCollection,
        onSelectMovie = { movie ->
            viewModel.closeCollection()
            if (movie.id != state.tmdbId || state.isTv) {
                onOpenDetail("movie", movie.id, movie)
            }
        },
        onDismiss = viewModel::closeCollection,
    )

    // Online Subtitles Search & Download Sheet
    WatchSubtitleSearchSheet(
        state = state.subtitleSheet,
        onSelectLanguage = { lang ->
            viewModel.openSubtitleSearch(
                jellyfinItemId = state.subtitleSheet.jellyfinItemId,
                language = lang,
            )
        },
        onDownloadSubtitle = viewModel::downloadRemoteSubtitle,
        onDismiss = viewModel::closeSubtitleSearch,
    )

    pendingDeleteOffline?.let { del ->
        PcConfirmDialog(
            title = "Delete offline download?",
            message = "Remove \"${del.title}\"${del.subtitle?.let { " ($it)" }.orEmpty()} (${WatchOfflineHelpers.formatBytes(del.downloadedBytes)}) from this phone?",
            confirmLabel = "Delete",
            dismissLabel = "Cancel",
            confirmVariant = PcButtonVariant.Danger,
            onConfirm = {
                viewModel.deleteOfflineDownload(del.jellyfinItemId)
                pendingDeleteOffline = null
            },
            onDismiss = { pendingDeleteOffline = null },
        )
    }

    if (pendingDownloadMovie || pendingDownloadEpisode != null) {
        val dlTitle = pendingDownloadEpisode?.let { ep ->
            "Download S${ep.seasonNumber} · E${ep.episodeNumber}"
        } ?: "Download quality"
        DownloadQualitySheet(
            title = dlTitle,
            preferredProfile = state.preferredDownloadProfile,
            onSelect = { profile ->
                val ep = pendingDownloadEpisode
                pendingDownloadMovie = false
                pendingDownloadEpisode = null
                if (ep != null) {
                    viewModel.downloadEpisode(ep, profile = profile.wire)
                } else {
                    viewModel.downloadMovie(profile = profile.wire)
                }
            },
            onDismiss = {
                pendingDownloadMovie = false
                pendingDownloadEpisode = null
            },
        )
    }
}

private data class DetailKvRow(
    val label: String,
    val value: String,
    val url: String? = null,
)

private fun buildDetailKvRows(
    item: SeerrItem?,
    isTv: Boolean,
    runtimeStr: String?,
): List<DetailKvRow> {
    if (item == null) return emptyList()
    val rows = mutableListOf<DetailKvRow>()
    item.mediaStatus?.takeIf { it.isNotBlank() }?.let {
        rows.add(DetailKvRow("Status", it))
    }
    SeerrHelpers.formatDate(item.releaseDate)?.let {
        rows.add(DetailKvRow(if (isTv) "First aired" else "Release date", it))
    }
    if (isTv) {
        SeerrHelpers.formatDate(item.lastAirDate)?.let {
            rows.add(DetailKvRow("Last aired", it))
        }
    }
    runtimeStr?.let {
        rows.add(DetailKvRow(if (isTv) "Episode runtime" else "Runtime", it))
    }
    if (isTv && (item.numberOfSeasons != null || item.numberOfEpisodes != null)) {
        val parts = buildList {
            item.numberOfSeasons?.let { add("$it ${if (it == 1) "season" else "seasons"}") }
            item.numberOfEpisodes?.let { add("$it ${if (it == 1) "episode" else "episodes"}") }
        }
        if (parts.isNotEmpty()) {
            rows.add(DetailKvRow("Length", parts.joinToString(" · ")))
        }
    }
    if (isTv && item.networks.isNotEmpty()) {
        rows.add(DetailKvRow("Network", item.networks.joinToString(", ")))
    } else if (item.studios.isNotEmpty()) {
        rows.add(DetailKvRow("Studio", item.studios.joinToString(", ")))
    }
    if (item.spokenLanguages.isNotEmpty()) {
        rows.add(DetailKvRow("Languages", item.spokenLanguages.joinToString(", ")))
    }
    if (item.countries.isNotEmpty()) {
        rows.add(DetailKvRow("Country", item.countries.joinToString(", ")))
    }
    SeerrHelpers.formatMoney(item.budget)?.let {
        rows.add(DetailKvRow("Budget", it))
    }
    SeerrHelpers.formatMoney(item.revenue)?.let {
        rows.add(DetailKvRow("Revenue", it))
    }
    item.imdbId?.takeIf { it.isNotBlank() }?.let { imdb ->
        rows.add(DetailKvRow("IMDb", imdb, url = "https://www.imdb.com/title/$imdb/"))
    }
    return rows
}

private enum class RatingSourceKind {
    IMDB,
    RT_CRITICS_FRESH,
    RT_CRITICS_ROTTEN,
    RT_AUDIENCE_UPRIGHT,
    RT_AUDIENCE_SPILLED,
    TMDB,
}

private data class RatingCellData(
    val key: String,
    val kind: RatingSourceKind,
    val value: String,
    val sub: String?,
)

@Composable
private fun SeerrRatingsStrip(
    ratings: SeerrRatings,
    modifier: Modifier = Modifier,
    horizontalPadding: androidx.compose.ui.unit.Dp = 18.dp,
) {
    val colors = LocalPcColors.current
    val cells = buildList {
        ratings.imdb?.takeIf { it.score > 0.0 }?.let { imdb ->
            add(
                RatingCellData(
                    key = "imdb",
                    kind = RatingSourceKind.IMDB,
                    value = SeerrHelpers.formatVoteAverage(imdb.score) ?: return@let,
                    sub = SeerrHelpers.formatCompactCount(imdb.count),
                ),
            )
        }
        ratings.rt?.criticsScore?.let { score ->
            val ratingText = ratings.rt.criticsRating.orEmpty()
            val fresh = when {
                ratingText.contains("rotten", ignoreCase = true) -> false
                ratingText.contains("fresh", ignoreCase = true) -> true
                else -> score >= 60
            }
            add(
                RatingCellData(
                    key = "rt-critics",
                    kind = if (fresh) RatingSourceKind.RT_CRITICS_FRESH else RatingSourceKind.RT_CRITICS_ROTTEN,
                    value = "$score%",
                    sub = null,
                ),
            )
        }
        ratings.rt?.audienceScore?.let { score ->
            val ratingText = ratings.rt.audienceRating.orEmpty()
            val upright = when {
                ratingText.contains("spilled", ignoreCase = true) -> false
                ratingText.contains("upright", ignoreCase = true) -> true
                else -> score >= 60
            }
            add(
                RatingCellData(
                    key = "rt-audience",
                    kind = if (upright) RatingSourceKind.RT_AUDIENCE_UPRIGHT else RatingSourceKind.RT_AUDIENCE_SPILLED,
                    value = "$score%",
                    sub = null,
                ),
            )
        }
        ratings.tmdb?.takeIf { it.score > 0.0 }?.let { tmdb ->
            add(
                RatingCellData(
                    key = "tmdb",
                    kind = RatingSourceKind.TMDB,
                    value = SeerrHelpers.formatVoteAverage(tmdb.score) ?: return@let,
                    sub = SeerrHelpers.formatCompactCount(tmdb.count),
                ),
            )
        }
    }

    if (cells.isEmpty()) return

    val ratingsListState = rememberLazyListState()
    LazyRow(
        state = ratingsListState,
        modifier = modifier
            .fillMaxWidth()
            .pcHorizontalWheelScroll(ratingsListState),
        contentPadding = PaddingValues(horizontal = horizontalPadding),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(cells, key = { it.key }) { cell ->
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.surface)
                    .border(0.5.dp, colors.hairline, RoundedCornerShape(12.dp))
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                RatingSourceLogo(kind = cell.kind)
                Text(
                    text = cell.value,
                    color = colors.text,
                    style = TabularNumStyle.copy(
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    maxLines = 1,
                )
                if (!cell.sub.isNullOrBlank()) {
                    Text(
                        text = cell.sub,
                        color = colors.textFaint,
                        style = TabularNumStyle.copy(fontSize = 11.5.sp),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun RatingSourceLogo(kind: RatingSourceKind) {
    when (kind) {
        RatingSourceKind.IMDB -> {
            Image(
                painter = painterResource(id = R.drawable.ic_rating_imdb),
                contentDescription = "IMDb",
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .height(16.dp)
                    .width(32.dp),
            )
        }
        RatingSourceKind.TMDB -> {
            Image(
                painter = painterResource(id = R.drawable.ic_rating_tmdb),
                contentDescription = "TMDB",
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .height(15.dp)
                    .width(35.dp),
            )
        }
        RatingSourceKind.RT_CRITICS_FRESH -> {
            Image(
                painter = painterResource(id = R.drawable.ic_rating_rt_fresh),
                contentDescription = "Rotten Tomatoes Fresh",
                contentScale = ContentScale.Fit,
                modifier = Modifier.size(18.dp),
            )
        }
        RatingSourceKind.RT_CRITICS_ROTTEN -> {
            Image(
                painter = painterResource(id = R.drawable.ic_rating_rt_rotten),
                contentDescription = "Rotten Tomatoes Rotten",
                contentScale = ContentScale.Fit,
                modifier = Modifier.size(18.dp),
            )
        }
        RatingSourceKind.RT_AUDIENCE_UPRIGHT -> {
            Image(
                painter = painterResource(id = R.drawable.ic_rating_rt_aud_fresh),
                contentDescription = "Rotten Tomatoes Audience Fresh",
                contentScale = ContentScale.Fit,
                modifier = Modifier.size(18.dp),
            )
        }
        RatingSourceKind.RT_AUDIENCE_SPILLED -> {
            Image(
                painter = painterResource(id = R.drawable.ic_rating_rt_aud_rotten),
                contentDescription = "Rotten Tomatoes Audience Spilled",
                contentScale = ContentScale.Fit,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun SeerrCastCard(
    member: SeerrCastMember,
    onClick: () -> Unit,
) {
    val colors = LocalPcColors.current
    val interactionSource = remember { MutableInteractionSource() }
    Column(
        modifier = Modifier
            .width(108.dp)
            .pcPressScale(interactionSource = interactionSource, pressedScale = 0.965f)
            .clip(RoundedCornerShape(12.dp))
            .background(colors.surface)
            .pcHoverHighlight()
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(),
                onClick = onClick,
            ),
    ) {
        Box(
            modifier = Modifier
                .size(width = 108.dp, height = 132.dp)
                .background(colors.surfaceRaised),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.Person,
                contentDescription = null,
                tint = colors.textFaint,
                modifier = Modifier.size(32.dp),
            )
            if (!member.profilePath.isNullOrBlank()) {
                AsyncImage(
                    model = member.profilePath,
                    contentDescription = member.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        Column(
            modifier = Modifier.padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = member.name,
                color = colors.text,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                lineHeight = 17.sp,
                minLines = 2,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = member.character.trim().ifEmpty { " " },
                color = colors.textFaint,
                fontSize = 11.5.sp,
                lineHeight = 15.sp,
                minLines = 1,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun SeerrRecommendationCard(
    item: SeerrItem,
    onClick: () -> Unit,
) {
    val colors = LocalPcColors.current
    val badge = SeerrHelpers.statusBadge(item.status)
    val interactionSource = remember { MutableInteractionSource() }
    Column(
        modifier = Modifier
            .width(114.dp)
            .pcPressScale(interactionSource = interactionSource, pressedScale = 0.965f)
            .clip(RoundedCornerShape(12.dp))
            .background(colors.surface)
            .pcHoverHighlight()
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(),
                onClick = onClick,
            ),
    ) {
        Box(
            modifier = Modifier
                .size(width = 114.dp, height = 168.dp)
                .background(colors.surfaceRaised),
        ) {
            Icon(
                imageVector = if (item.isTv) Icons.Rounded.Tv else Icons.Rounded.Movie,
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
            if (badge != null) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(6.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(colors.mediaChip)
                        .border(0.5.dp, colors.mediaChipBorder, RoundedCornerShape(999.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = badge.label,
                        color = colors.onMedia,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                    )
                }
            }
        }
        Column(
            modifier = Modifier.padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = item.title,
                color = colors.text,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                lineHeight = 16.sp,
                minLines = 2,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                item.year?.let { year ->
                    Text(
                        text = year.toString(),
                        color = colors.textFaint,
                        style = TabularNumStyle.copy(fontSize = 11.5.sp),
                    )
                }
                SeerrRatingInline(voteAverage = item.voteAverage)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SeerrSeasonPickerSheet(
    title: String,
    seasons: List<SeerrSeason>,
    selectedSeasons: Set<Int>,
    allSelected: Boolean,
    pickableCount: Int,
    submitting: Boolean,
    onToggleSeason: (Int) -> Unit,
    onToggleAll: () -> Unit,
    onSubmit: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalPcColors.current
    val reducedMotion = rememberReducedMotion()

    PcBottomSheet(
        onDismissRequest = { if (!submitting) onDismiss() },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Select seasons",
                        color = colors.text,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = title,
                        color = colors.textDim,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (pickableCount > 1) {
                    Text(
                        text = if (allSelected) "Clear" else "Select all",
                        color = colors.accent,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable(onClick = onToggleAll)
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                    )
                }
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 380.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(colors.surface),
            ) {
                itemsIndexed(seasons, key = { _, s -> s.seasonNumber }) { idx, season ->
                    val locked = !SeerrHelpers.isRequestableSeason(season.status)
                    val checked = season.seasonNumber in selectedSeasons
                    val sub = buildList {
                        if (season.episodeCount > 0) add("${season.episodeCount} eps")
                        season.airDate?.take(4)?.takeIf { it.all(Char::isDigit) }?.let { add(it) }
                    }.joinToString(" · ").takeIf { it.isNotEmpty() }

                    PcListRow(
                        title = season.name.ifBlank { "Season ${season.seasonNumber}" },
                        subtitle = sub,
                        showChevron = false,
                        showDivider = idx < seasons.lastIndex,
                        onClick = if (locked) null else {
                            { onToggleSeason(season.seasonNumber) }
                        },
                        trailingContent = {
                            if (locked) {
                                SeerrStatusPill(status = season.status)
                            } else {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    SeerrStatusPill(status = season.status)
                                    AnimatedContent(
                                        targetState = checked,
                                        transitionSpec = {
                                            if (reducedMotion) {
                                                EnterTransition.None togetherWith ExitTransition.None
                                            } else {
                                                (scaleIn(
                                                    initialScale = 0.78f,
                                                    animationSpec = PcMotion.springSnappy(),
                                                ) + fadeIn(tween(PcMotion.FadeFast))) togetherWith
                                                    (scaleOut(
                                                        targetScale = 0.82f,
                                                        animationSpec = tween(100),
                                                    ) + fadeOut(tween(100)))
                                            }
                                        },
                                        label = "sheetSeasonCheckbox",
                                    ) { isChecked ->
                                        Icon(
                                            imageVector = if (isChecked) {
                                                Icons.Rounded.CheckBox
                                            } else {
                                                Icons.Rounded.CheckBoxOutlineBlank
                                            },
                                            contentDescription = null,
                                            tint = if (isChecked) colors.accent else colors.textFaint,
                                            modifier = Modifier.size(22.dp),
                                        )
                                    }
                                }
                            }
                        },
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PcButton(
                    label = "Cancel",
                    onClick = onDismiss,
                    variant = PcButtonVariant.Subtle,
                    enabled = !submitting,
                    modifier = Modifier.weight(0.45f),
                )
                PcButton(
                    label = if (selectedSeasons.isNotEmpty()) {
                        "Request ${selectedSeasons.size} ${if (selectedSeasons.size == 1) "season" else "seasons"}"
                    } else {
                        "Select seasons"
                    },
                    onClick = onSubmit,
                    variant = PcButtonVariant.Primary,
                    icon = Icons.Rounded.Add,
                    busy = submitting,
                    enabled = !submitting && selectedSeasons.isNotEmpty(),
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun WatchActiveDownloadCard(
    download: WatchDownloadItem,
) {
    val colors = LocalPcColors.current
    val pct = download.percent.roundToInt().coerceIn(0, 100)
    val barColor = if (download.status == "warning") colors.warn else colors.accent
    val statusLower = download.status.lowercase()
    val isLiveDownloading = statusLower == "downloading" || statusLower == "importing"
    val statusLabel = when (statusLower) {
        "importing" -> "Importing"
        "queued" -> "Queued"
        "paused" -> "Paused"
        "warning" -> "Needs attention"
        else -> "Downloading"
    }
    val headerTitle = buildString {
        append(statusLabel)
        if (!download.episodeLabel.isNullOrBlank()) {
            append(" · ")
            append(download.episodeLabel)
        }
    }
    val subSuffix = buildList {
        if (!download.eta.isNullOrBlank()) add("${download.eta} left")
        if (download.sizeLeft > 0L) add("${SeerrHelpers.formatDownloadBytes(download.sizeLeft)} remaining")
    }.joinToString(" · ")

    PcCard(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Download,
                    contentDescription = null,
                    tint = barColor,
                    modifier = Modifier.size(18.dp),
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = headerTitle,
                            color = colors.text,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (isLiveDownloading) {
                            PcStatusDot(color = barColor, size = 6.dp)
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        RollingNumberText(
                            text = "$pct%",
                            color = barColor,
                            style = TabularNumStyle.copy(
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            label = "activeDownloadPct",
                        )
                        if (subSuffix.isNotEmpty()) {
                            Text(
                                text = "· $subSuffix",
                                color = colors.textDim,
                                style = TabularNumStyle.copy(fontSize = 12.sp),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            PcProgressBar(
                progress = (download.percent / 100.0).toFloat().coerceIn(0f, 1f),
                color = barColor,
                height = 4.dp,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun WatchEpisodeRow(
    episode: WatchEpisode,
    offlineItem: OfflineWatchItem?,
    enqueuingDownload: Boolean,
    togglingWatched: Boolean,
    resolveImageUrl: (String?) -> String?,
    playingOnTv: Boolean,
    playEnabled: Boolean,
    onPlayOnPhone: () -> Unit,
    onToggleWatched: () -> Unit,
    onDownloadAction: () -> Unit,
    onPlayOnTv: (forcePicker: Boolean) -> Unit,
) {
    val colors = LocalPcColors.current
    val reducedMotion = rememberReducedMotion()
    val stillUrl = resolveImageUrl(episode.still)
    val runtimeStr = SeerrHelpers.formatRuntime(episode.runtimeMinutes)
    val isOfflineReady = offlineItem?.isCompleted == true
    val canPlay = (episode.available && !episode.jellyfinItemId.isNullOrBlank()) || isOfflineReady
    val epPlayed = episode.played ||
        (offlineItem?.isCompleted == true && offlineItem.isWatched && (offlineItem.resumeDirty || offlineItem.playbackEnded == true))
    val epResumeTicks = SeerrHelpers.effectiveResumeTicks(
        serverResumeTicks = episode.positionTicks,
        serverPlayed = epPlayed,
        offlineItem = offlineItem,
    )
    val epResumeLabel = SeerrHelpers.formatResumeTimestamp(epResumeTicks)
    val metaLine = buildList {
        runtimeStr?.let { add(it) }
        when {
            epResumeLabel != null -> add("Resume $epResumeLabel")
            epPlayed -> add("Watched")
            isOfflineReady -> add("Downloaded")
            episode.progressPct > 0.0 -> add("${episode.progressPct.roundToInt()}% watched")
            episode.available -> add("Available")
            else -> SeerrHelpers.formatDate(episode.airDate)?.let { add(it) }
        }
    }.joinToString(" · ")
    val rowInteraction = remember { MutableInteractionSource() }
    val windowInfo = LocalPcWindowInfo.current
    var menuExpanded by remember { mutableStateOf(false) }
    var menuAnchor by remember { mutableStateOf(Offset.Zero) }

    Box(modifier = Modifier.fillMaxWidth()) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (canPlay) {
                    Modifier
                        .pcPressScale(interactionSource = rowInteraction, pressedScale = 0.985f)
                        .pcHoverHighlight(interactionSource = rowInteraction)
                        .onSecondaryClick { offset ->
                            menuAnchor = offset
                            menuExpanded = true
                        }
                        .clickable(
                            interactionSource = rowInteraction,
                            indication = ripple(),
                            onClick = onPlayOnPhone,
                        )
                } else {
                    Modifier
                },
            )
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 16:9 episode still thumbnail with play badge, watched checkmark & resume progress bar
            Box(
                modifier = Modifier
                    .width(if (windowInfo.isDesktopLayout) 144.dp else 114.dp)
                    .aspectRatio(16f / 9f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(colors.surfaceRaised),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Tv,
                    contentDescription = null,
                    tint = colors.textFaint,
                    modifier = Modifier
                        .size(20.dp)
                        .align(Alignment.Center),
                )
                if (!stillUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = stillUrl,
                        contentDescription = episode.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                if (canPlay) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .size(30.dp)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.58f))
                            .border(0.5.dp, Color.White.copy(alpha = 0.28f), CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PlayArrow,
                            contentDescription = "Play episode",
                            tint = Color.White,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                val epBadgeState = when {
                    episode.played -> 2
                    episode.available -> 1
                    else -> 0
                }
                AnimatedContent(
                    targetState = epBadgeState,
                    transitionSpec = {
                        if (reducedMotion) {
                            EnterTransition.None togetherWith ExitTransition.None
                        } else {
                            (scaleIn(
                                initialScale = 0.7f,
                                animationSpec = PcMotion.springSnappy(),
                            ) + fadeIn(tween(PcMotion.FadeFast))) togetherWith
                                (scaleOut(
                                    targetScale = 0.75f,
                                    animationSpec = tween(100),
                                ) + fadeOut(tween(100)))
                        }
                    },
                    label = "episodeThumbBadge",
                    modifier = Modifier.align(Alignment.TopEnd),
                ) { badgeKind ->
                    when (badgeKind) {
                        2 -> {
                            Box(
                                modifier = Modifier
                                    .padding(4.dp)
                                    .size(18.dp)
                                    .clip(CircleShape)
                                    .background(colors.mediaChip),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.CheckCircle,
                                    contentDescription = "Watched",
                                    tint = colors.ok,
                                    modifier = Modifier.size(14.dp),
                                )
                            }
                        }
                        1 -> {
                            Box(
                                modifier = Modifier
                                    .padding(5.dp)
                                    .size(12.dp)
                                    .clip(CircleShape)
                                    .background(colors.mediaChip),
                                contentAlignment = Alignment.Center,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(colors.ok),
                                )
                            }
                        }
                        else -> Unit
                    }
                }
                if (episode.progressPct > 0.0 && !episode.played) {
                    val targetFrac = (episode.progressPct / 100.0).toFloat().coerceIn(0.04f, 1f)
                    val animatedFrac by animateFloatAsState(
                        targetValue = targetFrac,
                        animationSpec = PcMotion.floatSpec(PcMotion.MeterDuration, reducedMotion),
                        label = "episodeProgressFrac",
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
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = "E${episode.episodeNumber} · ${episode.name.ifBlank { "Episode ${episode.episodeNumber}" }}",
                    color = if (canPlay) colors.text else colors.textDim,
                    style = TabularNumStyle.copy(
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        lineHeight = 18.sp,
                    ),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (metaLine.isNotEmpty()) {
                    Text(
                        text = metaLine,
                        color = if (isOfflineReady || (episode.available && !episode.played)) colors.ok else colors.textFaint,
                        style = TabularNumStyle.copy(fontSize = 12.sp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // Per-episode actions: Mark Watched + Offline Download + Play on TV
            if (canPlay) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (episode.available && !episode.jellyfinItemId.isNullOrBlank()) {
                        val watchedInteraction = remember { MutableInteractionSource() }
                        var prevPlayed by remember(episode.jellyfinItemId) { mutableStateOf(episode.played) }
                        val watchedPopScale = remember(episode.jellyfinItemId) { Animatable(1f) }
                        LaunchedEffect(episode.played, reducedMotion) {
                            if (episode.played && !prevPlayed && !reducedMotion) {
                                watchedPopScale.snapTo(0.86f)
                                watchedPopScale.animateTo(
                                    targetValue = 1.18f,
                                    animationSpec = spring(
                                        dampingRatio = Spring.DampingRatioMediumBouncy,
                                        stiffness = Spring.StiffnessMedium,
                                    ),
                                )
                                watchedPopScale.animateTo(
                                    targetValue = 1f,
                                    animationSpec = PcMotion.SpringSnappy,
                                )
                            } else if (reducedMotion) {
                                watchedPopScale.snapTo(1f)
                            }
                            prevPlayed = episode.played
                        }
                        val watchedBg by animateColorAsState(
                            targetValue = if (episode.played) colors.okSoft else colors.surfaceRaised,
                            animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                            label = "epWatchedBg",
                        )
                        val watchedTint by animateColorAsState(
                            targetValue = if (episode.played) colors.ok else colors.textDim,
                            animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                            label = "epWatchedTint",
                        )
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .pcPressScale(
                                    interactionSource = watchedInteraction,
                                    pressedScale = 0.90f,
                                    enabled = !togglingWatched,
                                )
                                .graphicsLayer {
                                    scaleX = watchedPopScale.value
                                    scaleY = watchedPopScale.value
                                }
                                .clip(CircleShape)
                                .background(watchedBg)
                                .clickable(
                                    enabled = !togglingWatched,
                                    interactionSource = watchedInteraction,
                                    indication = ripple(),
                                    onClick = onToggleWatched,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            AnimatedContent(
                                targetState = togglingWatched to episode.played,
                                transitionSpec = {
                                    if (reducedMotion) {
                                        EnterTransition.None togetherWith ExitTransition.None
                                    } else {
                                        (scaleIn(
                                            initialScale = 0.72f,
                                            animationSpec = PcMotion.springSnappy(),
                                        ) + fadeIn(tween(PcMotion.FadeFast))) togetherWith
                                            (scaleOut(
                                                targetScale = 0.78f,
                                                animationSpec = tween(100),
                                            ) + fadeOut(tween(100)))
                                    }
                                },
                                label = "epWatchedIcon",
                            ) { (isBusy, isPlayed) ->
                                if (isBusy) {
                                    CircularProgressIndicator(
                                        color = colors.accent,
                                        strokeWidth = 2.dp,
                                        modifier = Modifier.size(15.dp),
                                    )
                                } else {
                                    Icon(
                                        imageVector = if (isPlayed) Icons.Rounded.CheckCircle else Icons.Rounded.Check,
                                        contentDescription = if (isPlayed) "Mark unwatched" else "Mark watched",
                                        tint = watchedTint,
                                        modifier = Modifier.size(17.dp),
                                    )
                                }
                            }
                        }
                    }

                    // Download / Progress / Downloaded action button
                    val dlInteraction = remember { MutableInteractionSource() }
                    val dlBg by animateColorAsState(
                        targetValue = if (isOfflineReady) colors.accentSoft else colors.surfaceRaised,
                        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                        label = "epDlBg",
                    )
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .pcPressScale(
                                interactionSource = dlInteraction,
                                pressedScale = 0.90f,
                                enabled = !enqueuingDownload,
                            )
                            .clip(CircleShape)
                            .background(dlBg)
                            .clickable(
                                enabled = !enqueuingDownload,
                                interactionSource = dlInteraction,
                                indication = ripple(),
                                onClick = onDownloadAction,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        when {
                            enqueuingDownload -> {
                                CircularProgressIndicator(
                                    color = colors.accent,
                                    strokeWidth = 2.dp,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                            offlineItem?.status == OfflineDownloadStatus.DOWNLOADING -> {
                                CircularProgressIndicator(
                                    progress = { offlineItem.progressFraction.coerceIn(0.05f, 1f) },
                                    color = colors.accent,
                                    trackColor = colors.meterTrack,
                                    strokeWidth = 2.5.dp,
                                    modifier = Modifier.size(22.dp),
                                )
                                Icon(
                                    imageVector = Icons.Rounded.Pause,
                                    contentDescription = "Pause download",
                                    tint = colors.accent,
                                    modifier = Modifier.size(12.dp),
                                )
                            }
                            offlineItem?.status == OfflineDownloadStatus.QUEUED -> {
                                CircularProgressIndicator(
                                    color = colors.accent,
                                    strokeWidth = 2.dp,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                            offlineItem?.status == OfflineDownloadStatus.COMPLETED -> {
                                Icon(
                                    imageVector = Icons.Rounded.OfflinePin,
                                    contentDescription = "Downloaded offline",
                                    tint = colors.accent,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                            offlineItem?.status == OfflineDownloadStatus.PAUSED ||
                                offlineItem?.status == OfflineDownloadStatus.FAILED -> {
                                Icon(
                                    imageVector = Icons.Rounded.Download,
                                    contentDescription = "Resume download",
                                    tint = colors.warn,
                                    modifier = Modifier.size(17.dp),
                                )
                            }
                            else -> {
                                Icon(
                                    imageVector = Icons.Rounded.Download,
                                    contentDescription = "Download episode",
                                    tint = colors.textDim,
                                    modifier = Modifier.size(17.dp),
                                )
                            }
                        }
                    }

                    // Play on TV action button (tap = smart cast, long-press / right-click = pick TV)
                    if (episode.available && !episode.jellyfinItemId.isNullOrBlank()) {
                        val tvInteraction = remember { MutableInteractionSource() }
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .pcPressScale(
                                    interactionSource = tvInteraction,
                                    pressedScale = 0.90f,
                                    enabled = playEnabled,
                                )
                                .clip(CircleShape)
                                .background(colors.surfaceRaised)
                                .pcHoverHighlight(enabled = playEnabled)
                                .onSecondaryClick(enabled = playEnabled) { onPlayOnTv(true) }
                                .combinedClickable(
                                    enabled = playEnabled,
                                    interactionSource = tvInteraction,
                                    indication = ripple(),
                                    onClick = { onPlayOnTv(false) },
                                    onLongClick = { onPlayOnTv(true) },
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (playingOnTv) {
                                CircularProgressIndicator(
                                    color = colors.accent,
                                    strokeWidth = 2.dp,
                                    modifier = Modifier.size(15.dp),
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Rounded.Tv,
                                    contentDescription = "Play episode on TV",
                                    tint = colors.textDim,
                                    modifier = Modifier.size(17.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        if (episode.overview.isNotBlank()) {
            Text(
                text = episode.overview,
                color = colors.textDim,
                fontSize = 12.5.sp,
                lineHeight = 17.5.sp,
                maxLines = if (windowInfo.isDesktopLayout) 3 else 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }

    if (canPlay) {
        PcContextDropdownMenu(
            expanded = menuExpanded,
            onDismissRequest = { menuExpanded = false },
            anchorOffset = menuAnchor,
            headerTitle = "E${episode.episodeNumber} · ${episode.name.ifBlank { "Episode ${episode.episodeNumber}" }}",
            headerSubtitle = metaLine.takeIf { it.isNotBlank() },
        ) {
            PcContextMenuItem(
                label = "Play here",
                icon = Icons.Rounded.PlayArrow,
                iconTint = colors.accent,
                onClick = {
                    menuExpanded = false
                    onPlayOnPhone()
                },
            )
            if (episode.available && !episode.jellyfinItemId.isNullOrBlank()) {
                PcContextMenuItem(
                    label = "Play on TV",
                    icon = Icons.Rounded.Tv,
                    enabled = playEnabled,
                    onClick = {
                        menuExpanded = false
                        onPlayOnTv(false)
                    },
                )
                PcContextMenuItem(
                    label = "Choose TV device…",
                    icon = Icons.Rounded.Tv,
                    enabled = playEnabled,
                    onClick = {
                        menuExpanded = false
                        onPlayOnTv(true)
                    },
                )
                PcContextMenuItem(
                    label = if (episode.played) "Mark unwatched" else "Mark watched",
                    icon = if (episode.played) Icons.Rounded.CheckCircle else Icons.Rounded.Check,
                    enabled = !togglingWatched,
                    onClick = {
                        menuExpanded = false
                        onToggleWatched()
                    },
                )
            }
            PcContextMenuItem(
                label = if (isOfflineReady) "Delete offline download" else "Download offline",
                icon = if (isOfflineReady) Icons.Rounded.OfflinePin else Icons.Rounded.Download,
                enabled = !enqueuingDownload,
                onClick = {
                    menuExpanded = false
                    onDownloadAction()
                },
            )
        }
    }
    }
}

@Composable
private fun WatchTogetherJoinRow(
    group: SyncPlayOpenGroup,
    onClick: () -> Unit,
) {
    val colors = LocalPcColors.current
    val dotColor = when (group.parsedState) {
        SyncPlayGroupState.PLAYING -> colors.accent
        SyncPlayGroupState.WAITING -> colors.warn
        else -> colors.textDim
    }
    val subtitle = buildList {
        val people = group.participants.map { SyncPlayHelpers.formatDisplayName(it) }
        if (people.isNotEmpty()) {
            add(people.joinToString(", "))
        }
        group.nowPlayingEpisodeLabel?.takeIf { it.isNotBlank() }?.let { add(it) }
        add(group.state)
    }.joinToString(" · ")

    val interactionSource = remember { MutableInteractionSource() }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .pcPressScale(interactionSource = interactionSource, pressedScale = 0.98f)
            .clip(RoundedCornerShape(16.dp))
            .background(colors.surface)
            .pcHoverHighlight()
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(),
                onClick = onClick,
            )
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            imageVector = Icons.Rounded.Group,
            contentDescription = null,
            tint = colors.textDim,
            modifier = Modifier.size(20.dp),
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                PcStatusDot(color = dotColor, size = 7.dp)
                Text(
                    text = "Watch together",
                    color = colors.text,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (subtitle.isNotBlank()) {
                Text(
                    text = subtitle,
                    color = colors.textFaint,
                    fontSize = 12.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = "Join",
                color = colors.accent,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium,
            )
            Icon(
                imageVector = Icons.Rounded.ChevronRight,
                contentDescription = "Join Watch together group",
                tint = colors.textFaint,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun GDriveArchiveRestoreCard(
    archive: GDriveArchiveInfo,
    jobs: List<TransferJob>,
    restoring: Boolean,
    error: String?,
    onRestoreAll: () -> Unit,
) {
    val colors = LocalPcColors.current
    val activeJob = jobs.firstOrNull { it.isActive }
    val sizeStr = if (archive.totalSizeBytes > 0L) WatchOfflineHelpers.formatBytes(archive.totalSizeBytes) else ""
    val subtitle = when {
        activeJob != null -> buildList {
            val pct = activeJob.pct.roundToInt().coerceIn(0, 100)
            add(if (activeJob.status == "queued") "Queued" else "Restoring $pct%")
            if (activeJob.speedBps > 0L) add(WatchOfflineHelpers.formatSpeed(activeJob.speedBps))
            activeJob.etaS?.takeIf { it > 0L }?.let { sec ->
                val mins = (sec + 59L) / 60L
                add("${mins}m left")
            }
        }.joinToString(" · ")
        archive.items.size > 1 -> buildList {
            add("${archive.items.size} archived seasons")
            if (sizeStr.isNotEmpty()) add(sizeStr)
        }.joinToString(" · ")
        else -> buildList {
            archive.items.firstOrNull()?.subtitle?.takeIf { it.isNotBlank() }?.let { add(it) }
            if (sizeStr.isNotEmpty()) add(sizeStr)
            add("Google Drive")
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
                Icon(
                    imageVector = Icons.Rounded.CloudDownload,
                    contentDescription = null,
                    tint = if (activeJob != null) colors.accent else colors.warn,
                    modifier = Modifier.size(20.dp),
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = if (activeJob != null) "Restoring to HDD" else "Archived on Google Drive",
                        color = colors.text,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (activeJob != null && activeJob.status != "queued") {
                        val restorePct = activeJob.pct.roundToInt().coerceIn(0, 100)
                        val restoreSuffix = buildList {
                            if (activeJob.speedBps > 0L) add(WatchOfflineHelpers.formatSpeed(activeJob.speedBps))
                            activeJob.etaS?.takeIf { it > 0L }?.let { sec ->
                                val mins = (sec + 59L) / 60L
                                add("${mins}m left")
                            }
                        }.joinToString(" · ")
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = "Restoring",
                                color = colors.textDim,
                                style = TabularNumStyle.copy(fontSize = 12.5.sp),
                            )
                            RollingNumberText(
                                text = "$restorePct%",
                                color = colors.accent,
                                style = TabularNumStyle.copy(
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                                label = "gdriveRestorePct",
                            )
                            if (restoreSuffix.isNotEmpty()) {
                                Text(
                                    text = "· $restoreSuffix",
                                    color = colors.textDim,
                                    style = TabularNumStyle.copy(fontSize = 12.5.sp),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    } else if (subtitle.isNotBlank()) {
                        Text(
                            text = subtitle,
                            color = colors.textDim,
                            style = TabularNumStyle.copy(fontSize = 12.5.sp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (activeJob == null && archive.archived) {
                    PcButton(
                        label = "Restore to HDD",
                        onClick = onRestoreAll,
                        variant = PcButtonVariant.Primary,
                        busy = restoring,
                        enabled = !restoring,
                        compact = true,
                    )
                }
            }
            if (activeJob != null) {
                val frac = (activeJob.pct / 100.0).toFloat().coerceIn(0f, 1f)
                PcProgressBar(
                    progress = frac,
                    color = colors.accent,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (!error.isNullOrBlank()) {
                Text(
                    text = error,
                    color = colors.bad,
                    fontSize = 12.sp,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DownloadQualitySheet(
    title: String,
    preferredProfile: String,
    onSelect: (WatchDownloadProfile) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    PcBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    color = colors.text,
                    style = type.collapsedTitle,
                )
                Text(
                    text = "Smaller copies encode via PC NVENC cache",
                    color = colors.textDim,
                    fontSize = 12.5.sp,
                )
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(colors.surfaceRaised),
            ) {
                WatchDownloadProfile.entries.forEachIndexed { idx, prof ->
                    val isDefault = prof.wire.equals(preferredProfile, ignoreCase = true)
                    val profInteraction = remember { MutableInteractionSource() }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .pcPressScale(interactionSource = profInteraction, pressedScale = 0.98f)
                            .heightIn(min = 56.dp)
                            .clickable(
                                interactionSource = profInteraction,
                                indication = ripple(),
                            ) { onSelect(prof) }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Download,
                            contentDescription = null,
                            tint = if (isDefault) colors.accent else colors.textDim,
                            modifier = Modifier.size(20.dp),
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = prof.label,
                                color = colors.text,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = prof.subtitle,
                                color = colors.textFaint,
                                style = TabularNumStyle.copy(fontSize = 12.5.sp),
                            )
                        }
                        if (isDefault) {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = "Default",
                                tint = colors.accent,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                    if (idx < WatchDownloadProfile.entries.lastIndex) {
                        HorizontalDivider(
                            color = colors.hairline,
                            thickness = 0.5.dp,
                            modifier = Modifier.padding(start = 46.dp),
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DetailPrimaryTvPlayButton(
    label: String,
    sentStatus: Boolean,
    busy: Boolean,
    enabled: Boolean,
    showSwitcher: Boolean,
    onClick: () -> Unit,
    onOpenPicker: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val reducedMotion = rememberReducedMotion()
    val isClickable = enabled && !busy
    val bg = if (enabled) colors.accent else colors.surfaceRaised
    val fg = if (enabled) colors.onAccent else colors.textFaint
    val shape = RoundedCornerShape(12.dp)
    val playInteraction = remember { MutableInteractionSource() }
    val switcherInteraction = remember { MutableInteractionSource() }

    Row(
        modifier = modifier
            .pcPressScale(
                interactionSource = playInteraction,
                pressedScale = 0.97f,
                enabled = isClickable,
            )
            .height(48.dp)
            .clip(shape)
            .background(bg)
            .alpha(if (enabled && busy) 0.85f else 1f),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .pcHoverHighlight(enabled = isClickable)
                .onSecondaryClick(enabled = isClickable) { onOpenPicker() }
                .combinedClickable(
                    enabled = isClickable,
                    role = Role.Button,
                    interactionSource = playInteraction,
                    indication = ripple(),
                    onClick = onClick,
                    onLongClick = onOpenPicker,
                )
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        ) {
            AnimatedContent(
                targetState = busy to sentStatus,
                transitionSpec = {
                    if (reducedMotion) {
                        EnterTransition.None togetherWith ExitTransition.None
                    } else {
                        (scaleIn(
                            initialScale = 0.78f,
                            animationSpec = PcMotion.springSnappy(),
                        ) + fadeIn(tween(PcMotion.FadeFast))) togetherWith
                            (scaleOut(
                                targetScale = 0.82f,
                                animationSpec = tween(100),
                            ) + fadeOut(tween(100)))
                    }
                },
                label = "detailPrimaryTvIcon",
            ) { (isBusy, isSent) ->
                if (isBusy) {
                    CircularProgressIndicator(
                        color = fg,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(18.dp),
                    )
                } else {
                    Icon(
                        imageVector = if (isSent) Icons.Rounded.Check else Icons.Rounded.Tv,
                        contentDescription = null,
                        tint = fg,
                        modifier = Modifier.size(19.dp),
                    )
                }
            }
            Text(
                text = label,
                color = fg,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (showSwitcher) {
            Box(
                modifier = Modifier
                    .width(1.dp)
                    .height(22.dp)
                    .background(fg.copy(alpha = 0.22f)),
            )
            Box(
                modifier = Modifier
                    .width(42.dp)
                    .fillMaxHeight()
                    .pcPressScale(
                        interactionSource = switcherInteraction,
                        pressedScale = 0.94f,
                        enabled = isClickable,
                    )
                    .pcHoverHighlight(enabled = isClickable)
                    .clickable(
                        enabled = isClickable,
                        role = Role.Button,
                        interactionSource = switcherInteraction,
                        indication = ripple(),
                        onClick = onOpenPicker,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.KeyboardArrowDown,
                    contentDescription = "Choose TV",
                    tint = fg,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

private data class DetailActionIconVisual(
    val busy: Boolean,
    val hasProgress: Boolean,
    val icon: ImageVector,
    val active: Boolean,
)

@Composable
private fun DetailActionStripItem(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    busy: Boolean = false,
    progressFraction: Float? = null,
    enabled: Boolean = true,
    mintPopFeedback: Boolean = false,
) {
    val colors = LocalPcColors.current
    val reducedMotion = rememberReducedMotion()
    val interactionSource = remember { MutableInteractionSource() }
    val activeColor = if (mintPopFeedback) colors.ok else colors.accent
    val targetIconTint = when {
        !enabled -> colors.textFaint
        active -> activeColor
        else -> colors.text
    }
    val targetLabelColor = when {
        !enabled -> colors.textFaint
        active -> activeColor
        else -> colors.textDim
    }
    val iconTint by animateColorAsState(
        targetValue = targetIconTint,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
        label = "detailActionIconTint",
    )
    val labelColor by animateColorAsState(
        targetValue = targetLabelColor,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
        label = "detailActionLabelColor",
    )

    var prevActive by remember { mutableStateOf(active) }
    val popScale = remember { Animatable(1f) }
    LaunchedEffect(active, mintPopFeedback, reducedMotion) {
        if (mintPopFeedback && active && !prevActive && !reducedMotion) {
            popScale.snapTo(0.84f)
            popScale.animateTo(
                targetValue = 1.20f,
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioMediumBouncy,
                    stiffness = Spring.StiffnessMedium,
                ),
            )
            popScale.animateTo(
                targetValue = 1f,
                animationSpec = PcMotion.SpringSnappy,
            )
        } else if (reducedMotion) {
            popScale.snapTo(1f)
        }
        prevActive = active
    }

    val haloBg by animateColorAsState(
        targetValue = if (mintPopFeedback && active) colors.okSoft else Color.Transparent,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeStandard, reducedMotion),
        label = "detailActionHalo",
    )

    Column(
        modifier = modifier
            .pcPressScale(
                interactionSource = interactionSource,
                pressedScale = 0.94f,
                enabled = enabled && !busy,
            )
            .clip(RoundedCornerShape(10.dp))
            .pcHoverHighlight(enabled = enabled && !busy)
            .clickable(
                enabled = enabled && !busy,
                role = Role.Button,
                interactionSource = interactionSource,
                indication = ripple(),
                onClick = onClick,
            )
            .padding(vertical = 8.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .graphicsLayer {
                    scaleX = popScale.value
                    scaleY = popScale.value
                }
                .clip(CircleShape)
                .background(haloBg),
            contentAlignment = Alignment.Center,
        ) {
            val iconVisual = DetailActionIconVisual(
                busy = busy,
                hasProgress = progressFraction != null,
                icon = icon,
                active = active,
            )
            AnimatedContent(
                targetState = iconVisual,
                contentKey = { v ->
                    when {
                        v.busy -> "busy"
                        v.hasProgress -> "progress"
                        else -> "icon:${v.icon.name}:${v.active}"
                    }
                },
                transitionSpec = {
                    if (reducedMotion) {
                        EnterTransition.None togetherWith ExitTransition.None
                    } else {
                        (scaleIn(
                            initialScale = 0.72f,
                            animationSpec = PcMotion.springSnappy(),
                        ) + fadeIn(tween(PcMotion.FadeFast))) togetherWith
                            (scaleOut(
                                targetScale = 0.78f,
                                animationSpec = tween(100),
                            ) + fadeOut(tween(100)))
                    }
                },
                label = "detailActionIconMorph",
            ) { visual ->
                when {
                    visual.busy -> {
                        CircularProgressIndicator(
                            color = colors.accent,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    visual.hasProgress -> {
                        Box(contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(
                                progress = { (progressFraction ?: 0.05f).coerceIn(0.05f, 1f) },
                                color = colors.accent,
                                trackColor = colors.meterTrack,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(22.dp),
                            )
                            Icon(
                                imageVector = visual.icon,
                                contentDescription = null,
                                tint = colors.accent,
                                modifier = Modifier.size(12.dp),
                            )
                        }
                    }
                    else -> {
                        Icon(
                            imageVector = visual.icon,
                            contentDescription = null,
                            tint = iconTint,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
            }
        }
        Text(
            text = label,
            color = labelColor,
            style = TabularNumStyle.copy(
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SeerrDetailContentSkeleton(
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .width(74.dp)
                .height(12.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(colors.surfaceRaised),
        )
        PcCard(modifier = Modifier.fillMaxWidth()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(0.95f)
                        .height(12.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(colors.surfaceRaised),
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth(0.88f)
                        .height(12.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(colors.surfaceRaised),
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth(0.64f)
                        .height(12.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(colors.surfaceRaised),
                )
            }
        }
    }
}

@Composable
private fun SeerrEpisodesSkeleton(
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    PcListCard(modifier = modifier.fillMaxWidth()) {
        repeat(3) { idx ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .width(114.dp)
                        .aspectRatio(16f / 9f)
                        .clip(RoundedCornerShape(8.dp))
                        .background(colors.surfaceRaised),
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(0.75f)
                            .height(13.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(colors.surfaceRaised),
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(0.45f)
                            .height(10.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(colors.surfaceRaised),
                    )
                }
            }
            if (idx < 2) {
                HorizontalDivider(
                    thickness = 0.5.dp,
                    color = colors.hairline,
                    modifier = Modifier.padding(horizontal = 14.dp),
                )
            }
        }
    }
}
