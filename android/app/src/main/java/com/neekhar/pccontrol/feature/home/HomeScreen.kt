package com.neekhar.pccontrol.feature.home

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material.icons.rounded.Work
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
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
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import coil3.compose.AsyncImage
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.neekhar.pccontrol.core.network.ApiTransport
import com.neekhar.pccontrol.core.network.PcApiClient
import com.neekhar.pccontrol.core.storage.LocalCache
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.PcDimens
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.LocalPcWindowInfo
import com.neekhar.pccontrol.core.ui.PcBottomSheet
import com.neekhar.pccontrol.core.ui.PcButton
import com.neekhar.pccontrol.core.ui.PcCard
import com.neekhar.pccontrol.core.ui.PcContentCrossfade
import com.neekhar.pccontrol.core.ui.PcDesktopTwoColumnRow
import com.neekhar.pccontrol.core.ui.PcListCard
import com.neekhar.pccontrol.core.ui.PcListRow
import com.neekhar.pccontrol.core.ui.PcMotion
import com.neekhar.pccontrol.core.ui.PcProgressBar
import com.neekhar.pccontrol.core.ui.PcScaffold
import com.neekhar.pccontrol.core.ui.PcSectionLabel
import com.neekhar.pccontrol.core.ui.PcStatItem
import com.neekhar.pccontrol.core.ui.PcStatStrip
import com.neekhar.pccontrol.core.ui.PcStatusDot
import com.neekhar.pccontrol.core.ui.PcTone
import com.neekhar.pccontrol.core.ui.pcHoverHighlight
import com.neekhar.pccontrol.core.ui.pcPressScale
import com.neekhar.pccontrol.core.ui.rememberAdaptiveHorizontalPadding
import com.neekhar.pccontrol.core.ui.rememberReducedMotion
import com.neekhar.pccontrol.feature.cams.LinkKind
import com.neekhar.pccontrol.feature.cams.WebRtcCamLink
import com.neekhar.pccontrol.feature.cams.WebRtcLivePlayer
import com.neekhar.pccontrol.feature.cams.WebRtcRuntime
import com.neekhar.pccontrol.feature.seerr.WatchContinueItem
import com.neekhar.pccontrol.feature.system.ServiceHelpers
import com.neekhar.pccontrol.feature.tvremote.TvNowPlayingBar
import com.neekhar.pccontrol.feature.tvremote.TvRemoteUiState
import com.neekhar.pccontrol.feature.tvremote.TvRemoteViewModel
import com.neekhar.pccontrol.feature.watch.player.WatchMediaSegment
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayOpenGroup
import com.neekhar.pccontrol.feature.watch.voice.VoiceCallUiState
import com.neekhar.pccontrol.feature.watch.voice.VoiceChatManager
import com.neekhar.pccontrol.feature.watch.voice.rememberVoiceJoinAction
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import okhttp3.OkHttpClient
import org.webrtc.VideoTrack
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/** Process-scoped last-frame cache for the 3 Home camera tiles so tab switches never flash blank. */
private val homeCamLastPainters = ConcurrentHashMap<String, Painter>()

@Composable
fun HomeScreen(
    api: PcApiClient,
    cache: LocalCache,
    onOpenVitals: () -> Unit,
    onOpenServices: () -> Unit,
    onOpenConnection: () -> Unit,
    onOpenControls: () -> Unit,
    onOpenServiceDetail: (String) -> Unit,
    continueWatching: WatchContinueItem?,
    onResumeWatch: (WatchContinueItem) -> Unit,
    onOpenCams: (initialTab: String?) -> Unit,
    onOpenSeerr: () -> Unit,
    onOpenSpace: () -> Unit,
    onOpenDownloads: () -> Unit,
    onOpenAgentView: () -> Unit,
    onOpenSettings: () -> Unit,
    onUnlockKeyring: () -> Unit = onOpenSettings,
    onOpenJobs: () -> Unit = {},
    tvRemoteViewModel: TvRemoteViewModel? = null,
    onOpenTvRemote: () -> Unit = {},
    voiceChatManager: VoiceChatManager? = null,
    isMember: Boolean = false,
    displayName: String = "",
    modifier: Modifier = Modifier,
    viewModel: HomeViewModel = viewModel(
        key = if (isMember) "home_vm_member" else "home_vm_admin",
        factory = HomeViewModel.factory(api, cache, isMember = isMember),
    ),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val activeTransport by api.activeTransport.collectAsStateWithLifecycle()
    val tvState: TvRemoteUiState? = if (tvRemoteViewModel != null) {
        tvRemoteViewModel.uiState.collectAsStateWithLifecycle().value
    } else {
        null
    }
    val voiceState: VoiceCallUiState? = if (voiceChatManager != null) {
        voiceChatManager.state.collectAsStateWithLifecycle().value
    } else {
        null
    }
    val joinVoiceWithPermission = rememberVoiceJoinAction(voiceChatManager)
    var isResumed by remember { mutableStateOf(false) }

    LifecycleResumeEffect(viewModel, tvRemoteViewModel) {
        isResumed = true
        viewModel.onResume()
        tvRemoteViewModel?.setMiniBarOwnerActive("home", true)
        onPauseOrDispose {
            isResumed = false
            viewModel.onPause()
            tvRemoteViewModel?.setMiniBarOwnerActive("home", false)
        }
    }

    HomeScreenContent(
        state = state,
        okHttpClient = api.okHttpClient,
        isResumed = isResumed,
        isTailscale = activeTransport == ApiTransport.TAILSCALE,
        tvState = tvState,
        resolveTvImageUrl = { path -> tvRemoteViewModel?.resolveImageUrl(path) },
        resolveWatchImageUrl = { path ->
            path?.trim()?.takeIf { it.isNotEmpty() }?.let { api.resolveUrl(it) }
        },
        onToggleTvPlayPause = { tvRemoteViewModel?.togglePlayPause() },
        onSkipTvSegment = { seg -> tvRemoteViewModel?.seekToPositionMs(seg.endMs) },
        onOpenTvRemote = onOpenTvRemote,
        voiceState = voiceState,
        onToggleTvVoice = if (voiceChatManager != null) {
            { group: SyncPlayOpenGroup ->
                if (voiceState?.isActive != true) {
                    joinVoiceWithPermission(
                        group.groupId,
                        group.nowPlayingTitle ?: group.groupName,
                    )
                }
            }
        } else {
            null
        },
        onRefresh = {
            viewModel.refresh(isPullToRefresh = true)
            tvRemoteViewModel?.refreshNow(userInitiated = false)
        },
        onOpenVitals = onOpenVitals,
        onOpenServices = onOpenServices,
        onOpenConnection = onOpenConnection,
        onOpenControls = onOpenControls,
        onOpenServiceDetail = onOpenServiceDetail,
        continueWatching = continueWatching,
        onResumeWatch = onResumeWatch,
        onOpenCams = onOpenCams,
        onOpenSeerr = onOpenSeerr,
        onOpenSpace = onOpenSpace,
        onOpenDownloads = onOpenDownloads,
        onOpenJobs = onOpenJobs,
        onOpenAgentView = onOpenAgentView,
        onOpenSettings = onOpenSettings,
        onUnlockKeyring = onUnlockKeyring,
        isMember = isMember,
        displayName = displayName,
        modifier = modifier,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreenContent(
    state: HomeUiState,
    onRefresh: () -> Unit,
    onOpenVitals: () -> Unit,
    onOpenServices: () -> Unit,
    onOpenConnection: () -> Unit,
    onOpenControls: () -> Unit,
    onOpenServiceDetail: (String) -> Unit,
    continueWatching: WatchContinueItem?,
    onResumeWatch: (WatchContinueItem) -> Unit,
    onOpenCams: (initialTab: String?) -> Unit,
    onOpenSeerr: () -> Unit,
    onOpenSpace: () -> Unit,
    onOpenDownloads: () -> Unit,
    onOpenAgentView: () -> Unit,
    onOpenSettings: () -> Unit,
    onUnlockKeyring: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenJobs: () -> Unit = {},
    okHttpClient: OkHttpClient? = null,
    isResumed: Boolean = false,
    isTailscale: Boolean = true,
    tvState: TvRemoteUiState? = null,
    resolveTvImageUrl: (String?) -> String? = { null },
    resolveWatchImageUrl: (String?) -> String? = { it },
    onToggleTvPlayPause: () -> Unit = {},
    onSkipTvSegment: ((WatchMediaSegment) -> Unit)? = null,
    onOpenTvRemote: () -> Unit = {},
    voiceState: VoiceCallUiState? = null,
    onToggleTvVoice: ((SyncPlayOpenGroup) -> Unit)? = null,
    isMember: Boolean = false,
    displayName: String = "",
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val context = LocalContext.current
    val windowInfo = LocalPcWindowInfo.current
    val useDesktopBento = windowInfo.isDesktopLayout
    val pullState = rememberPullToRefreshState()
    val listState = rememberLazyListState()
    val isCamerasVisible by remember(listState) {
        derivedStateOf {
            val visible = listState.layoutInfo.visibleItemsInfo
            visible.any { it.key == "cameras" || it.key == "desktop_bento" }
        }
    }
    val snapshotsEnabled = !isMember &&
        isTailscale &&
        isResumed &&
        isCamerasVisible &&
        state.catCamEnabled &&
        !state.isOffline &&
        state.baseUrl.isNotBlank()
    val heroLiveEnabled = snapshotsEnabled && okHttpClient != null

    LaunchedEffect(heroLiveEnabled) {
        if (heroLiveEnabled) {
            WebRtcRuntime.prewarmAsync(context)
        }
    }

    val hostTitle = remember(state.info?.host, state.baseUrl) {
        formatHomeTitle(state.info?.host, fallbackUrl = state.baseUrl)
    }
    val homeTitle = if (isMember && displayName.isNotBlank()) "Hi, $displayName" else hostTitle
    val uptimeSubtitle = remember(state.vitals?.uptime) { formatHomeUptimeSubtitle(state.vitals?.uptime) }
    val attention = remember(state.keyring, state.health, isMember) {
        if (isMember) {
            null
        } else {
            buildHomeAttentionSummary(
                keyring = state.keyring,
                vpn = state.health?.vpn,
                problems = state.health?.problems.orEmpty(),
            )
        }
    }

    val headerStatusText = when {
        state.isOffline -> "Offline"
        isMember -> hostTitle.takeIf { it.isNotBlank() && it != homeTitle }
        else -> uptimeSubtitle
    }
    val headerStatusTone = if (state.isOffline) PcTone.Bad else PcTone.Ok

    PcScaffold(
        title = homeTitle,
        statusText = headerStatusText,
        statusTone = headerStatusTone,
        showStatusDot = state.isOffline || (!isMember && uptimeSubtitle != null),
        listState = listState,
        applyNavigationBarPadding = false,
        modifier = modifier,
    ) { innerPadding ->
        val topPad = innerPadding.calculateTopPadding()
        val extraSidePad = (rememberAdaptiveHorizontalPadding(
            maxWidth = if (useDesktopBento) 1240.dp else 1040.dp,
            wideContent = true,
        ) - PcDimens.ScreenPad).coerceAtLeast(0.dp)
        PullToRefreshBox(
            isRefreshing = state.isRefreshing,
            onRefresh = onRefresh,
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
                    start = extraSidePad,
                    end = extraSidePad,
                    top = topPad,
                    bottom = PcDimens.Space8,
                ),
                verticalArrangement = Arrangement.spacedBy(0.dp),
            ) {
                // Vitals Stat Strip (admin only)
                if (!isMember) {
                item(key = "vitals_strip") {
                    val v = state.vitals
                    val stripPhase = when {
                        v != null -> 2
                        !state.loaded -> 1
                        else -> 0
                    }
                    Box(modifier = Modifier.padding(horizontal = PcDimens.ScreenPad)) {
                        PcContentCrossfade(
                            targetState = stripPhase,
                            durationMillis = PcMotion.CrossfadeSkeleton,
                            label = "homeVitalsStripCrossfade",
                        ) { phase ->
                            when (phase) {
                                2 -> {
                                    val vitals = v ?: return@PcContentCrossfade
                                    val gib = 1024.0 * 1024.0 * 1024.0
                                    val cpuTemp = ServiceHelpers.primaryCpuTemp(vitals)
                                    val statItems = buildList {
                                        add(
                                            PcStatItem(
                                                label = "CPU",
                                                value = "${vitals.cpu.roundToInt()}",
                                                unit = "%",
                                                valueColor = if (vitals.cpu >= 80.0) colors.warn else null,
                                            ),
                                        )
                                        add(
                                            PcStatItem(
                                                label = "Memory",
                                                value = String.format(Locale.US, "%.1f", vitals.mem.used / gib),
                                                unit = "/ ${(vitals.mem.total / gib).roundToInt()} GB",
                                                valueColor = if (vitals.mem.pct >= 80.0) colors.warn else null,
                                            ),
                                        )
                                        add(
                                            PcStatItem(
                                                label = "Temp",
                                                value = cpuTemp?.let { "${it.roundToInt()}" } ?: "–",
                                                unit = if (cpuTemp != null) "°C" else null,
                                                valueColor = when {
                                                    cpuTemp == null -> null
                                                    cpuTemp >= 85.0 -> colors.bad
                                                    cpuTemp >= 70.0 -> colors.warn
                                                    else -> null
                                                },
                                            ),
                                        )
                                        val freeBytes = state.hddFreeBytes
                                        if (useDesktopBento && freeBytes != null) {
                                            val hddGb = freeBytes / gib
                                            val hddText = if (hddGb >= 1024.0) {
                                                String.format(Locale.US, "%.1f", hddGb / 1024.0) to "TB free"
                                            } else {
                                                "${hddGb.roundToInt()}" to "GB free"
                                            }
                                            add(
                                                PcStatItem(
                                                    label = "Storage",
                                                    value = hddText.first,
                                                    unit = hddText.second,
                                                ),
                                            )
                                        }
                                    }
                                    PcStatStrip(
                                        onClick = onOpenVitals,
                                        items = statItems,
                                    )
                                }
                                0 -> PcStatStrip(
                                    items = listOf("CPU", "Memory", "Temp").map { PcStatItem(it, "–") },
                                    onClick = onOpenVitals,
                                )
                                1 -> {
                                    PcCard {
                                        Text(
                                            text = "Loading vitals…",
                                            color = colors.textDim,
                                            style = type.body,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                }

                if (state.isOffline) {
                    item(key = "offline_banner") {
                        PcListCard(Modifier.padding(horizontal = PcDimens.ScreenPad).padding(top = 12.dp)) {
                            PcListRow(
                                title = "Can't reach the server",
                                subtitle = if (isMember) "Pull down to retry" else "Check connection",
                                danger = true,
                                icon = Icons.Rounded.WifiOff,
                                onClick = if (isMember) onRefresh else onOpenConnection,
                                showDivider = false,
                            )
                        }
                    }
                } else if (attention != null) {
                    item(key = "needs_attention") {
                        HomeIncidents(attention.items) { issue ->
                            when (issue.action) {
                                HomeAttentionAction.UNLOCK_KEYRING -> onUnlockKeyring()
                                HomeAttentionAction.OPEN_DOWNLOADS -> onOpenDownloads()
                                HomeAttentionAction.OPEN_SPACE -> onOpenSpace()
                                HomeAttentionAction.OPEN_SETTINGS -> onOpenControls()
                                HomeAttentionAction.OPEN_SERVICES ->
                                    issue.unit?.let(onOpenServiceDetail) ?: onOpenServices()
                            }
                        }
                    }
                }

                if (useDesktopBento) {
                    item(key = "desktop_bento") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = PcDimens.ScreenPad)
                                .padding(top = 20.dp),
                        ) {
                            PcDesktopTwoColumnRow(
                                useTwoColumns = true,
                                leftWeight = 1.15f,
                                rightWeight = 1f,
                                horizontalGap = 20.dp,
                                verticalGap = 18.dp,
                                left = {
                                    // Watch section
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        PcSectionLabel(label = "Watch", prominent = true) {
                                            if (!state.isOffline && (tvState?.isPlaying == true || continueWatching != null)) {
                                                HomeSectionActionButton("Browse", onClick = onOpenSeerr)
                                            }
                                        }
                                        if (!state.isOffline && tvState?.isPlaying == true) {
                                            TvNowPlayingBar(
                                                state = tvState,
                                                resolveImageUrl = resolveTvImageUrl,
                                                onTogglePlayPause = onToggleTvPlayPause,
                                                onOpenRemote = onOpenTvRemote,
                                                onSkipSegment = onSkipTvSegment,
                                                voiceState = voiceState,
                                                onToggleVoice = onToggleTvVoice,
                                            )
                                        } else {
                                            val resume = continueWatching?.takeUnless { state.isOffline }
                                            if (resume != null) {
                                                HomeWatchResumeCard(
                                                    resume = resume,
                                                    artUrl = resolveWatchImageUrl(
                                                        resume.backdrop?.takeIf { it.isNotBlank() } ?: resume.poster,
                                                    ),
                                                    onClick = { onResumeWatch(resume) },
                                                )
                                            } else {
                                                PcListCard {
                                                    PcListRow(
                                                        title = "Browse Watch",
                                                        subtitle = "Movies, TV & offline downloads",
                                                        icon = Icons.Rounded.Movie,
                                                        showDivider = false,
                                                        onClick = onOpenSeerr,
                                                    )
                                                }
                                            }
                                        }
                                    }

                                    // Cameras mosaic card (admin only)
                                    if (!isMember && state.catCamEnabled) {
                                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                            ) {
                                                PcSectionLabel(label = "Cameras", prominent = true)
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                                ) {
                                                    HomeSectionActionButton(
                                                        label = "Replay",
                                                        onClick = { onOpenCams("replay") },
                                                    )
                                                    HomeSectionActionButton(
                                                        label = "Music",
                                                        onClick = { onOpenCams("music") },
                                                    )
                                                }
                                            }
                                            CamerasMosaicCard(
                                                baseUrl = state.baseUrl,
                                                okHttpClient = okHttpClient,
                                                snapshotsEnabled = snapshotsEnabled,
                                                heroLiveEnabled = heroLiveEnabled,
                                                detectState = state.detectState,
                                                latestSighting = state.latestSighting,
                                                onClick = { onOpenCams(null) },
                                            )
                                        }
                                    }
                                },
                                right = {
                                    HomeRoutes(
                                        state = state,
                                        tvState = tvState,
                                        desktopBento = true,
                                        isMember = isMember,
                                        onOpenSeerr = onOpenSeerr,
                                        onOpenTvRemote = onOpenTvRemote,
                                        onOpenSpace = onOpenSpace,
                                        onOpenDownloads = onOpenDownloads,
                                        onOpenJobs = onOpenJobs,
                                        onOpenAgentView = onOpenAgentView,
                                        onOpenCams = onOpenCams,
                                        onOpenServices = onOpenServices,
                                        onOpenVitals = onOpenVitals,
                                        onOpenSettings = onOpenSettings,
                                    )
                                },
                            )
                        }
                    }
                } else {
                item(key = "activity") {
                    Column(
                        modifier = Modifier.padding(horizontal = PcDimens.ScreenPad).padding(top = 20.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PcSectionLabel(label = "Watch", prominent = true) {
                            if (!state.isOffline && (tvState?.isPlaying == true || continueWatching != null)) {
                                HomeSectionActionButton("Browse", onClick = onOpenSeerr)
                            }
                        }
                        if (!state.isOffline && tvState?.isPlaying == true) {
                            TvNowPlayingBar(
                                state = tvState,
                                resolveImageUrl = resolveTvImageUrl,
                                onTogglePlayPause = onToggleTvPlayPause,
                                onOpenRemote = onOpenTvRemote,
                                onSkipSegment = onSkipTvSegment,
                                voiceState = voiceState,
                                onToggleVoice = onToggleTvVoice,
                            )
                        } else {
                            val resume = continueWatching?.takeUnless { state.isOffline }
                            if (resume != null) {
                                HomeWatchResumeCard(
                                    resume = resume,
                                    artUrl = resolveWatchImageUrl(
                                        resume.backdrop?.takeIf { it.isNotBlank() } ?: resume.poster,
                                    ),
                                    onClick = { onResumeWatch(resume) },
                                )
                            } else {
                                PcListCard {
                                    PcListRow(
                                        title = "Browse Watch",
                                        subtitle = "Movies, TV & offline downloads",
                                        icon = Icons.Rounded.Movie,
                                        showDivider = false,
                                        onClick = onOpenSeerr,
                                    )
                                }
                            }
                        }
                    }
                }
                item(key = "routes") {
                    HomeRoutes(
                        state = state,
                        tvState = tvState,
                        isMember = isMember,
                        onOpenSeerr = onOpenSeerr,
                        onOpenTvRemote = onOpenTvRemote,
                        onOpenSpace = onOpenSpace,
                        onOpenDownloads = onOpenDownloads,
                        onOpenJobs = onOpenJobs,
                        onOpenAgentView = onOpenAgentView,
                        onOpenCams = onOpenCams,
                        onOpenServices = onOpenServices,
                        onOpenVitals = onOpenVitals,
                        onOpenSettings = onOpenSettings,
                    )
                }

                // Cameras section: rendered only for admin when Cat Cams are enabled in Settings
                if (!isMember && state.catCamEnabled) {
                    item(key = "cameras") {
                        Column(
                            modifier = Modifier.padding(horizontal = PcDimens.ScreenPad),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp),
                            ) {
                                Text(
                                    text = "Cameras",
                                    style = type.sectionLabel,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier
                                        .align(Alignment.BottomStart)
                                        .padding(start = 2.dp, bottom = PcDimens.Space2),
                                )
                                Row(
                                    modifier = Modifier.align(Alignment.BottomEnd),
                                    verticalAlignment = Alignment.Bottom,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    HomeSectionActionButton(
                                        label = "Replay",
                                        onClick = { onOpenCams("replay") },
                                    )
                                    HomeSectionActionButton(
                                        label = "Music",
                                        onClick = { onOpenCams("music") },
                                    )
                                }
                            }
                            CamerasMosaicCard(
                                baseUrl = state.baseUrl,
                                okHttpClient = okHttpClient,
                                snapshotsEnabled = snapshotsEnabled,
                                heroLiveEnabled = heroLiveEnabled,
                                detectState = state.detectState,
                                latestSighting = state.latestSighting,
                                onClick = { onOpenCams(null) },
                            )
                        }
                    }
                }
                }
            }
        }
    }
}

@Composable
private fun HomeWatchResumeCard(
    resume: WatchContinueItem,
    artUrl: String?,
    onClick: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val subtitle = listOfNotNull(
        resume.episodeLabel?.takeIf { it.isNotBlank() },
        resume.remainingMinutes?.takeIf { it > 0 }?.let { "$it min left" },
        if (resume.isNextUp) "Play next on phone" else "Resume on phone",
    ).joinToString(" · ")
    val progress = (resume.progressPct / 100.0).toFloat().takeIf { it.isFinite() && it > 0f }?.coerceIn(0.03f, 1f)

    PcCard(
        contentPadding = PaddingValues(10.dp),
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .width(112.dp)
                    .aspectRatio(16f / 9f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(colors.surfaceRaised),
                contentAlignment = Alignment.Center,
            ) {
                if (!artUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = artUrl,
                        contentDescription = resume.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Icon(
                        imageVector = if (resume.isTv) Icons.Rounded.Tv else Icons.Rounded.Movie,
                        contentDescription = null,
                        tint = colors.textFaint,
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = resume.title,
                    color = colors.text,
                    style = type.cardTitle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle.isNotEmpty()) {
                    Text(
                        text = subtitle,
                        color = colors.textDim,
                        style = type.micro,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (progress != null) {
                    PcProgressBar(
                        progress = progress,
                        modifier = Modifier.fillMaxWidth(),
                        color = colors.accent,
                        height = 3.dp,
                    )
                }
            }
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(colors.accentSoft)
                    .border(0.75.dp, colors.accent.copy(alpha = 0.45f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.PlayArrow,
                    contentDescription = "Resume",
                    tint = colors.accent,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
    }
}

@Composable
private fun HomeSectionActionButton(
    label: String,
    onClick: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val interactionSource = remember { MutableInteractionSource() }

    Box(
        modifier = Modifier
            .defaultMinSize(minWidth = 48.dp)
            .height(48.dp)
            .clickable(
                role = Role.Button,
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            ),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Box(
            modifier = Modifier
                .padding(bottom = 4.dp)
                .pcPressScale(interactionSource = interactionSource, pressedScale = 0.95f)
                .clip(RoundedCornerShape(8.dp))
                .pcHoverHighlight(interactionSource = interactionSource)
                .indication(interactionSource = interactionSource, indication = ripple())
                .padding(horizontal = 10.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                color = colors.accent,
                style = type.sectionLabel.copy(fontWeight = FontWeight.Medium),
                maxLines = 1,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomeIncidents(issues: List<HomeAttentionItem>, onOpen: (HomeAttentionItem) -> Unit) {
    val colors = LocalPcColors.current
    val first = issues.first()
    var showAll by remember { mutableStateOf(false) }
    PcListCard(Modifier.padding(horizontal = PcDimens.ScreenPad).padding(top = 12.dp)) {
        PcListRow(
            title = first.label,
            subtitle = first.detail,
            leading = {
                Icon(Icons.Rounded.Warning, null, tint = if (first.tone == HomeAttentionTone.BAD) colors.bad else colors.warn)
            },
            showDivider = false,
            onClick = { onOpen(first) },
            trailingContent = if (issues.size > 1) {
                { HomeSectionActionButton("+${issues.size - 1} more") { showAll = true } }
            } else null,
        )
    }
    if (showAll) {
        PcBottomSheet(title = "Needs attention", onDismissRequest = { showAll = false }) {
            LazyColumn {
                items(issues.size) { index ->
                    val issue = issues[index]
                    PcListRow(
                        title = issue.label,
                        subtitle = issue.detail,
                        onClick = {
                            showAll = false
                            onOpen(issue)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun CamerasMosaicCard(
    baseUrl: String,
    okHttpClient: OkHttpClient?,
    snapshotsEnabled: Boolean,
    heroLiveEnabled: Boolean,
    detectState: DetectState?,
    latestSighting: CatSighting?,
    onClick: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val loadedCams = remember { mutableStateMapOf<String, Boolean>() }
    val liveCount = HOME_CAMS.count { loadedCams[it.id] == true }

    // Local 3.5s snapshot ticker scoped to CamerasMosaicCard so HomeScreenContent never recomposes on ticks.
    var tick by remember { mutableLongStateOf(1L) }
    LaunchedEffect(snapshotsEnabled) {
        if (!snapshotsEnabled) return@LaunchedEffect
        while (isActive) {
            delay(HOME_CAM_SNAPSHOT_POLL_MS)
            tick += 1L
        }
    }

    PcCard(
        contentPadding = PaddingValues(0.dp),
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .background(colors.media),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            CameraHeroLiveTile(
                cam = HOME_CAMS[0],
                baseUrl = baseUrl,
                tick = tick,
                snapshotsEnabled = snapshotsEnabled,
                okHttpClient = okHttpClient,
                liveEnabled = heroLiveEnabled,
                onLoadState = { loaded -> loadedCams[HOME_CAMS[0].id] = loaded },
                modifier = Modifier
                    .weight(2f)
                    .fillMaxHeight(),
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                CameraSnapshotTile(
                    cam = HOME_CAMS[1],
                    baseUrl = baseUrl,
                    tick = tick,
                    snapshotsEnabled = snapshotsEnabled,
                    onLoadState = { loaded -> loadedCams[HOME_CAMS[1].id] = loaded },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                )
                CameraSnapshotTile(
                    cam = HOME_CAMS[2],
                    baseUrl = baseUrl,
                    tick = tick,
                    snapshotsEnabled = snapshotsEnabled,
                    onLoadState = { loaded -> loadedCams[HOME_CAMS[2].id] = loaded },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = if (liveCount > 0) "$liveCount live" else "${HOME_CAMS.size} cams",
                    color = colors.text,
                    style = type.body.tabular().copy(fontWeight = FontWeight.SemiBold),
                )
            }
            Spacer(modifier = Modifier.size(12.dp))
            Text(
                text = when {
                    latestSighting != null -> "Last cat seen ${PcFormatters.formatSeenAgo(latestSighting.ts)} · ${latestSighting.name}"
                    detectState != null -> "No cats yet"
                    else -> "Detector offline"
                },
                color = colors.textDim,
                style = type.caption,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private const val HOME_CAM_SNAPSHOT_POLL_MS = 3_500L

@Composable
private fun CameraHeroLiveTile(
    cam: CamDefinition,
    baseUrl: String,
    tick: Long,
    snapshotsEnabled: Boolean,
    okHttpClient: OkHttpClient?,
    liveEnabled: Boolean,
    onLoadState: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val context = LocalContext.current
    val safeMode = remember(context) { WebRtcRuntime.isSafeMode(context) }
    val activeSrc = if (liveEnabled && !safeMode && okHttpClient != null && baseUrl.isNotBlank()) {
        cam.id
    } else {
        null
    }

    // Lifecycle- & visibility-aware muted WebRTC video stream (recvonly video, no audio).
    // Tears down PeerConnection immediately when Home pauses, tab switches, or scrolls off-screen.
    val idleTrack = remember { MutableStateFlow<VideoTrack?>(null) }
    val link = remember(activeSrc, baseUrl, okHttpClient) {
        if (activeSrc == null || okHttpClient == null) {
            null
        } else {
            WebRtcCamLink(
                context = context,
                okHttpClient = okHttpClient,
                baseUrl = baseUrl,
                src = activeSrc,
                kind = LinkKind.VIDEO,
            )
        }
    }

    DisposableEffect(link) {
        link?.start()
        onDispose { link?.stop() }
    }

    val rawVideoTrack by (link?.videoTrack ?: idleTrack).collectAsState()
    val videoTrack = if (activeSrc != null) rawVideoTrack else null
    var firstFrameRendered by remember(cam.id, videoTrack) { mutableStateOf(false) }
    val videoLive = videoTrack != null && firstFrameRendered

    var lastPainter by remember(cam.id) { mutableStateOf(homeCamLastPainters[cam.id]) }
    var failed by remember(cam.id) { mutableStateOf(false) }

    LaunchedEffect(cam.id, lastPainter, videoLive) {
        if (videoLive || lastPainter != null) {
            onLoadState(true)
        }
    }

    // Keep refreshing JPEG fallback while waiting for first WebRTC frame (or in safe mode);
    // freeze JPEG polling once WebRTC video is actively rendering frames.
    var snapshotTick by remember(cam.id) { mutableStateOf(tick) }
    if (!videoLive) {
        snapshotTick = tick
    }

    val url = remember(baseUrl, cam.id, snapshotTick, snapshotsEnabled) {
        if (!snapshotsEnabled || baseUrl.isBlank()) null else "$baseUrl/api/frame.jpeg?src=${cam.id}&t=$snapshotTick"
    }

    val request = remember(url, context) {
        url?.let {
            ImageRequest.Builder(context)
                .data(it)
                .memoryCachePolicy(CachePolicy.DISABLED)
                .diskCachePolicy(CachePolicy.DISABLED)
                .crossfade(false)
                .build()
        }
    }

    val reducedMotion = rememberReducedMotion()
    val snapshotOverlayAlpha by animateFloatAsState(
        targetValue = if (videoLive) 0f else 1f,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeStandard, reducedMotion),
        label = "home_hero_snapshot_fade",
    )

    Box(
        modifier = modifier
            .background(colors.media)
            .clip(RoundedCornerShape(0.dp)),
    ) {
        val cached = lastPainter
        if (cached != null) {
            Image(
                painter = cached,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else if (!videoLive) {
            if (failed || request == null) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xFF161616)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.VideocamOff,
                        contentDescription = null,
                        tint = colors.onMediaDim,
                        modifier = Modifier.size(18.dp),
                    )
                }
            } else {
                CameraTileShimmer(modifier = Modifier.fillMaxSize())
            }
        }

        if (videoTrack != null) {
            WebRtcLivePlayer(
                videoTrack = videoTrack,
                zoomable = false,
                onFirstFrameRendered = { firstFrameRendered = true },
                modifier = Modifier.fillMaxSize(),
            )
        }

        if (request != null && snapshotOverlayAlpha > 0.01f) {
            AsyncImage(
                model = request,
                contentDescription = cam.name,
                contentScale = ContentScale.Crop,
                placeholder = cached,
                error = cached,
                onSuccess = { result ->
                    homeCamLastPainters[cam.id] = result.painter
                    lastPainter = result.painter
                    failed = false
                    onLoadState(true)
                },
                onError = {
                    if (lastPainter == null && !videoLive) {
                        failed = true
                        onLoadState(false)
                    }
                },
                modifier = Modifier
                    .fillMaxSize()
                    .alpha(snapshotOverlayAlpha),
            )
        }

        // Dark pill label always sits above both live frames and snapshot placeholders
        Row(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(6.dp)
                .clip(CircleShape)
                .background(colors.mediaChip)
                .border(0.5.dp, colors.mediaChipBorder, CircleShape)
                .padding(horizontal = 7.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (videoLive) {
                PcStatusDot(color = colors.bad, size = 5.dp)
            }
            Text(
                text = cam.name,
                color = colors.onMedia,
                style = type.micro,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun CameraSnapshotTile(
    cam: CamDefinition,
    baseUrl: String,
    tick: Long,
    snapshotsEnabled: Boolean,
    onLoadState: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val context = LocalContext.current
    var lastPainter by remember(cam.id) { mutableStateOf(homeCamLastPainters[cam.id]) }
    var failed by remember(cam.id) { mutableStateOf(false) }

    LaunchedEffect(cam.id, lastPainter) {
        if (lastPainter != null) {
            onLoadState(true)
        }
    }

    val url = remember(baseUrl, cam.id, tick, snapshotsEnabled) {
        if (!snapshotsEnabled || baseUrl.isBlank()) null else "$baseUrl/api/frame.jpeg?src=${cam.id}&t=$tick"
    }

    val request = remember(url, context) {
        url?.let {
            ImageRequest.Builder(context)
                .data(it)
                .memoryCachePolicy(CachePolicy.DISABLED)
                .diskCachePolicy(CachePolicy.DISABLED)
                .crossfade(false)
                .build()
        }
    }

    Box(
        modifier = modifier
            .background(colors.media)
            .clip(RoundedCornerShape(0.dp)),
    ) {
        if (lastPainter == null) {
            if (failed || request == null) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xFF161616)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.VideocamOff,
                        contentDescription = null,
                        tint = colors.onMediaDim,
                        modifier = Modifier.size(18.dp),
                    )
                }
            } else {
                CameraTileShimmer(modifier = Modifier.fillMaxSize())
            }
        }

        if (request != null) {
            AsyncImage(
                model = request,
                contentDescription = cam.name,
                contentScale = ContentScale.Crop,
                placeholder = lastPainter,
                error = lastPainter,
                onSuccess = { result ->
                    homeCamLastPainters[cam.id] = result.painter
                    lastPainter = result.painter
                    failed = false
                    onLoadState(true)
                },
                onError = {
                    if (lastPainter == null) {
                        failed = true
                        onLoadState(false)
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
        }

        // Dark pill label always sits above both live frames and loading shimmer placeholders
        Box(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(6.dp)
                .clip(CircleShape)
                .background(colors.mediaChip)
                .border(0.5.dp, colors.mediaChipBorder, CircleShape)
                .padding(horizontal = 7.dp, vertical = 2.dp),
        ) {
            Text(
                text = cam.name,
                color = colors.onMedia,
                style = type.micro,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun CameraTileShimmer(modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "home_cam_shimmer")
    val progress by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1350, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "home_cam_shimmer_progress",
    )
    val startX = -260f + progress * 720f
    val brush = Brush.linearGradient(
        colors = listOf(
            Color(0xFF161616),
            Color(0xFF252525),
            Color(0xFF161616),
        ),
        start = Offset(startX, 0f),
        end = Offset(startX + 260f, 160f),
    )
    Box(modifier = modifier.background(brush))
}

private data class HomeRoute(
    val id: String,
    val title: String,
    val icon: ImageVector,
    val subtitle: String?,
    val open: () -> Unit,
)

private val defaultShortcuts = listOf("remote", "downloads", "space", "services")
private val defaultMemberShortcuts = listOf("jobs", "watch", "remote", "downloads")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomeRoutes(
    state: HomeUiState,
    tvState: TvRemoteUiState?,
    desktopBento: Boolean = false,
    isMember: Boolean = false,
    onOpenSeerr: () -> Unit,
    onOpenTvRemote: () -> Unit,
    onOpenSpace: () -> Unit,
    onOpenDownloads: () -> Unit,
    onOpenJobs: () -> Unit,
    onOpenAgentView: () -> Unit,
    onOpenCams: (String?) -> Unit,
    onOpenServices: () -> Unit,
    onOpenVitals: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val context = LocalContext.current
    val preferences = remember(context) { context.getSharedPreferences("home", Context.MODE_PRIVATE) }
    val prefKey = if (isMember) "shortcuts_member" else "shortcuts"
    val fallbackShortcuts = if (isMember) defaultMemberShortcuts else defaultShortcuts
    var pinned by remember(preferences, prefKey) {
        mutableStateOf(preferences.getString(prefKey, null)?.split('|') ?: fallbackShortcuts)
    }
    var editing by remember { mutableStateOf(false) }
    val transfers = state.transfersSummary
    val routes = buildList<HomeRoute> {
        add(HomeRoute("watch", "Watch", Icons.Rounded.Movie, "Movies & TV", onOpenSeerr))
        val remoteStatus = if (tvState?.connected == true) "${tvState.deviceName} · Connected" else "Jellyfin remote"
        add(HomeRoute("remote", "TV Remote", Icons.Rounded.Tv, remoteStatus, onOpenTvRemote))
        val downloadStatus = transfers.subtitle ?: if (isMember) "Download status" else "qBittorrent & Drive transfers"
        add(HomeRoute("downloads", "Downloads", Icons.Rounded.Download, downloadStatus, onOpenDownloads))
        if (!isMember) {
            val diskStatus = state.hddFreeBytes?.let { "${PcFormatters.formatBytes(it, digits = 1)} free" }
            add(HomeRoute("space", "Space", Icons.Rounded.Storage, diskStatus, onOpenSpace))
            if (state.catCamEnabled) {
                add(HomeRoute("cameras", "Cameras", Icons.Rounded.Videocam, "Live, replay & music") { onOpenCams(null) })
            }
        }
        add(
            HomeRoute(
                "jobs",
                "Jobs",
                Icons.Rounded.Work,
                if (isMember) "Law internships & fresher roles" else "SWE roles & tailored CVs",
                onOpenJobs,
            ),
        )
        if (!isMember) {
            add(HomeRoute("capture", "Capture rules", Icons.Rounded.Visibility, "Proxy capture & website rewrites", onOpenAgentView))
            add(HomeRoute("vitals", "Vitals", Icons.Rounded.Speed, "CPU, memory & temperatures", onOpenVitals))
            add(HomeRoute("services", "Services", Icons.Rounded.Dns, "Status & logs", onOpenServices))
        }
        add(HomeRoute("settings", "Settings", Icons.Rounded.Settings, null, onOpenSettings))
        state.routes.sortedBy { it.name.lowercase() }.forEach { route ->
            val name = route.name.lowercase().replace(" ", "")
            if (name in setOf("catcams", "agentview", "capturerules", "seerr", "jellyseerr", "downloads", "space", "spacemanager", "jobs") ||
                route.path.trimEnd('/') in setOf("/cams", "/agentview", "/jobs", "/pc/jobs")
            ) return@forEach
            val key = route.id.ifBlank { route.url.ifBlank { route.name } }
            add(
                HomeRoute(
                    id = "server:${Uri.encode(key)}",
                    title = route.name,
                    icon = RouteIcons.forName(route.icon),
                    subtitle = route.subtitle.takeIf { it.isNotBlank() },
                    open = { launchExternalRoute(context, route) },
                ),
            )
        }
    }.distinctBy { it.id }
    val shortcuts = pinned.mapNotNull { id -> routes.find { it.id == id } }
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    Column(
        modifier = if (desktopBento) Modifier.fillMaxWidth() else Modifier.padding(horizontal = PcDimens.ScreenPad),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        PcSectionLabel(label = "Shortcuts", prominent = true) {
            HomeSectionActionButton("Edit") { editing = true }
        }
        if (desktopBento && shortcuts.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                shortcuts.chunked(2).forEach { rowItems ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        rowItems.forEach { route ->
                            val badgeText = when (route.id) {
                                "downloads" -> transfers.activeCount.takeIf { it > 0 }?.let { "$it active" } ?: route.subtitle
                                "space" -> route.subtitle
                                else -> route.subtitle
                            }
                            PcCard(
                                modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(14.dp),
                                onClick = route.open,
                            ) {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Icon(
                                            imageVector = route.icon,
                                            contentDescription = null,
                                            tint = colors.accent,
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                    Text(
                                        text = route.title,
                                        color = colors.text,
                                        style = type.cardTitle,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (!badgeText.isNullOrBlank()) {
                                        Text(
                                            text = badgeText,
                                            color = colors.textDim,
                                            style = type.caption.tabular(),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                        if (rowItems.size == 1) Spacer(modifier = Modifier.weight(1f))
                    }
                }
            }
        } else {
            PcListCard {
                shortcuts.forEachIndexed { index, route ->
                    PcListRow(
                        title = route.title,
                        icon = route.icon,
                        trailing = when (route.id) {
                            "downloads" -> transfers.activeCount.takeIf { it > 0 }?.let { "$it active" }
                            "space" -> route.subtitle
                            else -> null
                        },
                        showChevron = true,
                        showDivider = index < shortcuts.lastIndex,
                        onClick = route.open,
                    )
                }
                if (shortcuts.isEmpty()) {
                    PcListRow(title = "Choose shortcuts", onClick = { editing = true }, showDivider = false)
                }
            }
        }
        PcSectionLabel(label = "All routes", prominent = true, modifier = Modifier.padding(top = 12.dp))
        PcListCard {
            routes.forEachIndexed { index, route ->
                PcListRow(
                    title = route.title, icon = route.icon, subtitle = route.subtitle,
                    showDivider = index < routes.lastIndex, onClick = route.open,
                )
            }
        }
    }
    if (editing) {
        var selected by remember { mutableStateOf(shortcuts.map { it.id }) }
        PcBottomSheet(title = "Edit shortcuts", onDismissRequest = { editing = false }) {
            Text("Choose up to four in the order you want them shown.", style = LocalPcType.current.caption)
            LazyColumn(modifier = Modifier.weight(1f, fill = false)) {
                items(routes.size, key = { routes[it].id }) { index ->
                    val route = routes[index]
                    val position = selected.indexOf(route.id)
                    val canAdd = selected.size < 4
                    PcListRow(
                        title = route.title,
                        icon = route.icon,
                        selected = position >= 0,
                        trailing = if (position >= 0) "${position + 1} · Remove" else if (canAdd) "Add" else null,
                        showChevron = false,
                        onClick = when {
                            position >= 0 -> ({ selected = selected - route.id })
                            canAdd -> ({ selected = selected + route.id })
                            else -> null
                        },
                    )
                }
            }
            PcButton(
                label = "Save shortcuts",
                enabled = selected.isNotEmpty(),
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                onClick = {
                    pinned = selected
                    preferences.edit().putString(prefKey, selected.joinToString("|")).apply()
                    editing = false
                },
            )
        }
    }
}

private fun launchExternalRoute(context: Context, route: RouteItem) {
    val pkg = route.app?.takeIf { it.isNotBlank() }
    if (pkg != null) {
        val launchIntent = context.packageManager.getLaunchIntentForPackage(pkg)
        if (launchIntent != null) {
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching {
                context.startActivity(launchIntent)
                return
            }
        }
    }
    val url = route.url.takeIf { it.isNotBlank() } ?: return
    runCatching {
        val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(viewIntent)
    }
}
