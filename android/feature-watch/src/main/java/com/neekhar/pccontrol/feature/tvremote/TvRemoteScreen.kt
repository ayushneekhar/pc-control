package com.neekhar.pccontrol.feature.tvremote

import android.graphics.Bitmap
import android.text.format.DateFormat
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.Forward30
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PowerSettingsNew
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
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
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
import com.neekhar.pccontrol.core.ui.PcBannerVisibility
import com.neekhar.pccontrol.core.ui.PcButton
import com.neekhar.pccontrol.core.ui.PcButtonVariant
import com.neekhar.pccontrol.core.ui.PcCard
import com.neekhar.pccontrol.core.ui.PcContentCrossfade
import com.neekhar.pccontrol.core.ui.PcEmptyState
import com.neekhar.pccontrol.core.ui.PcErrorBanner
import com.neekhar.pccontrol.core.ui.PcIconButton
import com.neekhar.pccontrol.core.ui.PcMotion
import com.neekhar.pccontrol.core.ui.PcScaffold
import com.neekhar.pccontrol.core.ui.PcSectionLabel
import com.neekhar.pccontrol.core.ui.PcSegmentedControl
import com.neekhar.pccontrol.core.ui.PcTone
import com.neekhar.pccontrol.core.ui.RollingNumberText
import com.neekhar.pccontrol.core.ui.pcDesktopSegmentedWidth
import com.neekhar.pccontrol.core.ui.pcHoverHighlight
import com.neekhar.pccontrol.core.ui.pcPointerHand
import com.neekhar.pccontrol.core.ui.pcPressScale
import com.neekhar.pccontrol.core.ui.rememberAdaptiveHorizontalPadding
import com.neekhar.pccontrol.core.ui.rememberReducedMotion
import com.neekhar.pccontrol.feature.seerr.SeerrItem
import com.neekhar.pccontrol.feature.seerr.SeerrStatus
import com.neekhar.pccontrol.feature.watch.player.TrickplayTileCache
import com.neekhar.pccontrol.feature.watch.player.WatchChapter
import com.neekhar.pccontrol.feature.watch.player.WatchMediaSegment
import com.neekhar.pccontrol.feature.watch.player.WatchPlayerHelpers
import com.neekhar.pccontrol.feature.watch.player.WatchRemoteSubtitle
import com.neekhar.pccontrol.feature.watch.player.WatchSubtitleCue
import com.neekhar.pccontrol.feature.watch.player.WatchTrickplayInfo
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayGroupState
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayHelpers
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayOpenGroup
import com.neekhar.pccontrol.feature.watch.voice.SyncPlayAvatarStack
import com.neekhar.pccontrol.feature.watch.voice.RoomChatActionButton
import com.neekhar.pccontrol.feature.watch.voice.RoomChatBottomSheet
import com.neekhar.pccontrol.feature.watch.voice.RoomChatManager
import com.neekhar.pccontrol.feature.watch.voice.RoomChatPreview
import com.neekhar.pccontrol.feature.watch.voice.RoomChatPreviewPill
import com.neekhar.pccontrol.feature.watch.voice.RoomChatUiState
import com.neekhar.pccontrol.feature.watch.voice.SyncPlaySubtleActionButton
import com.neekhar.pccontrol.feature.watch.voice.VoiceCallUiState
import com.neekhar.pccontrol.feature.watch.voice.VoiceChatManager
import com.neekhar.pccontrol.feature.watch.voice.rememberVoiceJoinAction
import okhttp3.OkHttpClient
import java.util.Locale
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

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun TvRemoteScreen(
    viewModel: TvRemoteViewModel,
    onBack: () -> Unit,
    onOpenSeerr: () -> Unit,
    modifier: Modifier = Modifier,
    httpClient: OkHttpClient? = null,
    onOpenDetail: (mediaType: String, tmdbId: Int, seed: SeerrItem?) -> Unit = { _, _, _ -> },
    voiceChatManager: VoiceChatManager? = null,
    roomChatManager: RoomChatManager? = null,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val voiceState: VoiceCallUiState = if (voiceChatManager != null) {
        voiceChatManager.state.collectAsStateWithLifecycle().value
    } else {
        VoiceCallUiState()
    }
    val roomChatState: RoomChatUiState = if (roomChatManager != null) {
        roomChatManager.state.collectAsStateWithLifecycle().value
    } else {
        RoomChatUiState()
    }
    val joinVoiceWithPermission = rememberVoiceJoinAction(voiceChatManager)
    val colors = LocalPcColors.current
    val windowInfo = LocalPcWindowInfo.current
    val reducedMotion = rememberReducedMotion()
    val context = LocalContext.current
    val is24Hour = remember(context) { DateFormat.is24HourFormat(context) }
    val pullState = rememberPullToRefreshState()
    var activePicker by remember { mutableStateOf<ActiveTrackPicker?>(null) }
    var showDevicePicker by remember { mutableStateOf(false) }
    var showRoomChatSheet by remember { mutableStateOf(false) }

    val screenActiveSyncPlayGroup = state.activeSyncPlayGroup
    LaunchedEffect(
        roomChatManager,
        screenActiveSyncPlayGroup?.groupId,
        screenActiveSyncPlayGroup?.nowPlayingTitle,
        screenActiveSyncPlayGroup?.groupName,
    ) {
        roomChatManager?.setRoomSource(
            sourceKey = RoomChatManager.SOURCE_TV_REMOTE,
            roomId = screenActiveSyncPlayGroup?.groupId,
            roomName = screenActiveSyncPlayGroup?.nowPlayingTitle?.takeIf { it.isNotBlank() }
                ?: screenActiveSyncPlayGroup?.groupName,
        )
    }
    LaunchedEffect(screenActiveSyncPlayGroup?.groupId) {
        if (screenActiveSyncPlayGroup == null) {
            showRoomChatSheet = false
        }
    }
    LaunchedEffect(roomChatManager, showRoomChatSheet) {
        roomChatManager?.setChatOpen(showRoomChatSheet)
    }
    DisposableEffect(roomChatManager) {
        onDispose {
            roomChatManager?.setChatOpen(false)
        }
    }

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
            projectorName = state.projectorName,
            projectorIsOn = state.isProjectorOn,
            projectorPowerBusy = state.projectorPowerBusy,
            onPowerOnProjector = {
                showDevicePicker = false
                viewModel.powerOnProjector()
            },
            onToggleProjectorPower = {
                viewModel.toggleProjectorPower()
            },
        )
    }

    val remoteStatus = state.projectorRemoteStatus
    val (statusText, statusTone) = when {
        state.projectorPowerBusy && state.projectorPowerPendingAction == "on" -> "Waking projector…" to PcTone.Warn
        state.projectorPowerBusy && state.projectorPowerPendingAction == "off" -> "Putting projector to sleep…" to PcTone.Dim
        state.activeTab == TvRemoteTab.REMOTE -> when {
            remoteStatus?.pairingActive == true -> "Pairing projector…" to PcTone.Warn
            remoteStatus?.paired == true && remoteStatus.connected -> {
                val app = remoteStatus.currentAppLabel?.takeIf { it.isNotBlank() }
                (if (app != null) "Remote connected · $app" else "Remote connected") to PcTone.Ok
            }
            remoteStatus?.paired == true -> "Projector asleep" to PcTone.Dim
            else -> "Remote · Not paired" to PcTone.Faint
        }
        !state.loaded && state.session == null -> "Connecting…" to PcTone.Faint
        state.isPlaying && !state.isPaused -> "Playing" to PcTone.Ok
        state.isPlaying && state.isPaused -> "Paused" to PcTone.Warn
        state.connected -> "Connected · Idle" to PcTone.Dim
        state.projectorPowerState == ProjectorPowerStatus.ON -> "Projector on · Jellyfin idle" to PcTone.Dim
        state.projectorPowerState == ProjectorPowerStatus.ASLEEP -> "Standby" to PcTone.Dim
        else -> "Offline" to PcTone.Faint
    }

    val useTwoPane = windowInfo.useTwoPane
    val horizontalPad = rememberAdaptiveHorizontalPadding(
        maxWidth = if (useTwoPane) 1040.dp else 680.dp,
    )

    PcScaffold(
        modifier = modifier.then(
            if (!windowInfo.isCompact && !showRoomChatSheet && state.activeTab == TvRemoteTab.NOW_PLAYING && state.isPlaying) {
                Modifier.onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (event.key) {
                        Key.Spacebar -> {
                            viewModel.togglePlayPause()
                            true
                        }
                        Key.DirectionLeft -> {
                            viewModel.seekRelative(-10.0)
                            true
                        }
                        Key.DirectionRight -> {
                            viewModel.seekRelative(10.0)
                            true
                        }
                        Key.DirectionUp -> {
                            viewModel.volumeUp()
                            true
                        }
                        Key.DirectionDown -> {
                            viewModel.volumeDown()
                            true
                        }
                        Key.M -> {
                            viewModel.toggleMute()
                            true
                        }
                        else -> false
                    }
                }
            } else {
                Modifier
            },
        ),
        title = state.deviceName,
        statusText = statusText,
        statusTone = statusTone,
        showStatusDot = true,
        onBack = onBack,
        collapsing = false,
        actions = {
            val switchTvInteraction = remember { MutableInteractionSource() }
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .pcPressScale(interactionSource = switchTvInteraction, pressedScale = 0.92f)
                    .clip(CircleShape)
                    .pcPointerHand()
                    .clickable(
                        role = Role.Button,
                        interactionSource = switchTvInteraction,
                        indication = ripple(),
                    ) {
                        viewModel.refreshDevices()
                        showDevicePicker = true
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Tv,
                    contentDescription = "Switch TV",
                    tint = colors.textDim,
                    modifier = Modifier.size(22.dp),
                )
                if (state.availableDevices.size > 1) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(top = 6.dp, end = 6.dp)
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(colors.textFaint),
                    )
                }
            }
        },
    ) { innerPadding ->
        val topPad = innerPadding.calculateTopPadding()
        Box(modifier = Modifier.fillMaxSize()) {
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
                    .imePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(
                        start = horizontalPad,
                        end = horizontalPad,
                        top = topPad + 8.dp,
                        bottom = PcDimens.Space4,
                    ),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                PcSegmentedControl(
                    options = listOf("Now Playing", "Remote"),
                    selectedIndex = if (state.activeTab == TvRemoteTab.NOW_PLAYING) 0 else 1,
                    onSelect = { idx ->
                        viewModel.selectTab(
                            if (idx == 0) TvRemoteTab.NOW_PLAYING else TvRemoteTab.REMOTE,
                        )
                    },
                    modifier = Modifier.pcDesktopSegmentedWidth(360.dp),
                )

                state.projectorPowerActionLabel?.takeIf { it.isNotBlank() }?.let { powerLabel ->
                    PcCard(contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            CircularProgressIndicator(
                                color = colors.accent,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = powerLabel,
                                color = colors.text,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }

                PcBannerVisibility(
                    visible = !state.projectorPowerError.isNullOrBlank(),
                    label = "projectorPowerErrorBanner",
                ) {
                    state.projectorPowerError?.takeIf { it.isNotBlank() }?.let { powerErr ->
                        PcErrorBanner(
                            title = "Projector power",
                            message = powerErr,
                            tone = PcTone.Warn,
                        )
                    }
                }

                PcContentCrossfade(
                    targetState = state.activeTab,
                    label = "tvRemoteTabCrossfade",
                ) { activeTab ->
                    if (activeTab == TvRemoteTab.REMOTE) {
                        ProjectorRemotePanel(
                            projectorName = state.projectorName,
                            projectorIsOn = state.isProjectorOn,
                            projectorPowerBusy = state.projectorPowerBusy,
                            remoteStatus = state.projectorRemoteStatus,
                            inputMode = state.remoteInputMode,
                            pairingBusy = state.projectorRemotePairingBusy,
                            sendingText = state.projectorRemoteSendingText,
                            launchingApp = state.projectorRemoteLaunchingApp,
                            errorMessage = state.projectorRemoteError,
                            onSelectInputMode = viewModel::selectRemoteInputMode,
                            onStartPairing = viewModel::startProjectorRemotePairing,
                            onFinishPairing = viewModel::finishProjectorRemotePairing,
                            onCancelPairing = viewModel::cancelProjectorRemotePairing,
                            onUnpair = viewModel::unpairProjectorRemote,
                            onSendKey = viewModel::sendProjectorRemoteKey,
                            onSendText = viewModel::sendProjectorRemoteText,
                            onLaunchApp = viewModel::launchProjectorRemoteApp,
                            onTogglePower = viewModel::toggleProjectorPower,
                        )
                    } else {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(20.dp),
                        ) {
                            PcBannerVisibility(
                                visible = !state.commandError.isNullOrBlank(),
                                label = "tvCommandErrorBanner",
                            ) {
                                if (!state.commandError.isNullOrBlank()) {
                                    PcErrorBanner(
                                        title = "TV Remote",
                                        message = state.commandError,
                                        tone = PcTone.Warn,
                                    )
                                }
                            }

                            val activeSyncPlayGroup = state.activeSyncPlayGroup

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
                                val emptyTitle = when {
                                    state.projectorPowerBusy && state.projectorPowerPendingAction == "on" ->
                                        "Waking ${state.projectorName}…"
                                    state.isProjectorOn ->
                                        "${state.projectorName} is on"
                                    state.projectorPowerState == ProjectorPowerStatus.ASLEEP ->
                                        "${state.projectorName} is in standby"
                                    else ->
                                        "${state.deviceName} isn't connected"
                                }
                                val emptyBody = if (state.isProjectorOn) {
                                    "Open Jellyfin on your projector to control playback from here."
                                } else {
                                    "Power on ${state.projectorName} or open Jellyfin on any TV to control playback."
                                }
                                PcEmptyState(
                                    icon = Icons.Rounded.Tv,
                                    title = emptyTitle,
                                    body = emptyBody,
                                    action = {
                                        Column(
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            if (!state.isProjectorOn) {
                                                PcButton(
                                                    label = if (state.projectorPowerBusy) "Waking projector…" else "Power on",
                                                    onClick = { viewModel.powerOnProjector() },
                                                    variant = PcButtonVariant.Primary,
                                                    icon = Icons.Rounded.PowerSettingsNew,
                                                    busy = state.projectorPowerBusy,
                                                )
                                            }
                                            FlowRow(
                                                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                PcButton(
                                                    label = "Retry",
                                                    onClick = { viewModel.refreshNow(userInitiated = true) },
                                                    variant = PcButtonVariant.Subtle,
                                                    icon = Icons.Rounded.Refresh,
                                                )
                                                PcButton(
                                                    label = "Switch TV",
                                                    onClick = {
                                                        viewModel.refreshDevices()
                                                        showDevicePicker = true
                                                    },
                                                    variant = PcButtonVariant.Subtle,
                                                    icon = Icons.Rounded.Tv,
                                                )
                                            }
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
                        if (activeSyncPlayGroup != null) {
                            TvRoomRow(
                                group = activeSyncPlayGroup,
                                voiceState = voiceState,
                                onJoinVoice = if (voiceChatManager != null) {
                                    {
                                        joinVoiceWithPermission(
                                            activeSyncPlayGroup.groupId,
                                            activeSyncPlayGroup.nowPlayingTitle ?: activeSyncPlayGroup.groupName,
                                        )
                                    }
                                } else {
                                    null
                                },
                                roomChatState = roomChatState,
                                onOpenRoomChat = if (roomChatManager != null) {
                                    { showRoomChatSheet = true }
                                } else {
                                    null
                                },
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
                            )?.replaceFirst("Ends at ", "Ends ")
                        }

                        val openSubtitlesPicker: () -> Unit = {
                            viewModel.closeSubtitleSearch()
                            viewModel.closeSubtitleSync()
                            activePicker = ActiveTrackPicker.SUBTITLE
                        }

                        val joinRoomVoiceAction: (() -> Unit)? = if (activeSyncPlayGroup != null && voiceChatManager != null) {
                            {
                                joinVoiceWithPermission(
                                    activeSyncPlayGroup.groupId,
                                    activeSyncPlayGroup.nowPlayingTitle ?: activeSyncPlayGroup.groupName,
                                )
                            }
                        } else {
                            null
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
                                        endsAtText = endsAtText,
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

                                // Right pane: Scrubber + Transport + Utility Row + Volume + Room Row
                                Column(
                                    modifier = Modifier.weight(0.58f),
                                    verticalArrangement = Arrangement.spacedBy(20.dp),
                                ) {
                                    TvScrubberSection(
                                        displayedPositionSeconds = state.displayedPositionSeconds,
                                        durationSeconds = state.durationSeconds,
                                        isScrubbing = state.isScrubbing,
                                        scrubPositionSeconds = state.scrubPositionSeconds,
                                        canSeek = session.canSeek,
                                        showRemainingTime = state.showRemainingTime,
                                        chapters = state.chapters,
                                        trickplay = trickplay,
                                        tileCache = trickplayCache,
                                        onScrubChange = viewModel::onScrubChange,
                                        onScrubCommit = viewModel::onScrubCommit,
                                        onToggleTimeMode = viewModel::toggleTimeDisplayMode,
                                    )
                                    TvTransportSection(
                                        session = session,
                                        skipNavMode = state.skipNavMode,
                                        chapters = state.chapters,
                                        displayedPositionMs = state.displayedPositionMs,
                                        onPreviousTrack = viewModel::previousTrack,
                                        onNextTrack = viewModel::nextTrack,
                                        onPreviousChapter = viewModel::previousChapter,
                                        onNextChapter = viewModel::nextChapter,
                                        onSeekRelative = viewModel::seekRelative,
                                        onTogglePlayPause = viewModel::togglePlayPause,
                                    )
                                    TvUtilityRow(
                                        session = session,
                                        subtitleSearchAvailable = state.subtitleSearchAvailable,
                                        effectivePlaybackRate = state.effectivePlaybackRate,
                                        onOpenAudio = { activePicker = ActiveTrackPicker.AUDIO },
                                        onOpenSubtitles = openSubtitlesPicker,
                                        onOpenSpeed = { activePicker = ActiveTrackPicker.SPEED },
                                        onStop = viewModel::stop,
                                    )
                                    if (TvRemoteFormatters.isVolumeSupported(session)) {
                                        TvVolumeCard(
                                            session = session,
                                            onVolumeDown = viewModel::volumeDown,
                                            onToggleMute = viewModel::toggleMute,
                                            onVolumeUp = viewModel::volumeUp,
                                        )
                                    }
                                    if (activeSyncPlayGroup != null) {
                                        TvRoomRow(
                                            group = activeSyncPlayGroup,
                                            voiceState = voiceState,
                                            onJoinVoice = joinRoomVoiceAction,
                                            roomChatState = roomChatState,
                                            onOpenRoomChat = if (roomChatManager != null) {
                                                { showRoomChatSheet = true }
                                            } else {
                                                null
                                            },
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
                                endsAtText = endsAtText,
                                posterWidth = 100.dp,
                                verticalLayout = false,
                                onOpenDetail = openItemDetail,
                            )

                            TvScrubberSection(
                                displayedPositionSeconds = state.displayedPositionSeconds,
                                durationSeconds = state.durationSeconds,
                                isScrubbing = state.isScrubbing,
                                scrubPositionSeconds = state.scrubPositionSeconds,
                                canSeek = session.canSeek,
                                showRemainingTime = state.showRemainingTime,
                                chapters = state.chapters,
                                trickplay = trickplay,
                                tileCache = trickplayCache,
                                onScrubChange = viewModel::onScrubChange,
                                onScrubCommit = viewModel::onScrubCommit,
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
                                onPreviousTrack = viewModel::previousTrack,
                                onNextTrack = viewModel::nextTrack,
                                onPreviousChapter = viewModel::previousChapter,
                                onNextChapter = viewModel::nextChapter,
                                onSeekRelative = viewModel::seekRelative,
                                onTogglePlayPause = viewModel::togglePlayPause,
                            )

                            TvUtilityRow(
                                session = session,
                                subtitleSearchAvailable = state.subtitleSearchAvailable,
                                effectivePlaybackRate = state.effectivePlaybackRate,
                                onOpenAudio = { activePicker = ActiveTrackPicker.AUDIO },
                                onOpenSubtitles = openSubtitlesPicker,
                                onOpenSpeed = { activePicker = ActiveTrackPicker.SPEED },
                                onStop = viewModel::stop,
                            )

                            if (TvRemoteFormatters.isVolumeSupported(session)) {
                                TvVolumeCard(
                                    session = session,
                                    onVolumeDown = viewModel::volumeDown,
                                    onToggleMute = viewModel::toggleMute,
                                    onVolumeUp = viewModel::volumeUp,
                                )
                            }

                            if (activeSyncPlayGroup != null) {
                                TvRoomRow(
                                    group = activeSyncPlayGroup,
                                    voiceState = voiceState,
                                    onJoinVoice = joinRoomVoiceAction,
                                    roomChatState = roomChatState,
                                    onOpenRoomChat = if (roomChatManager != null) {
                                        { showRoomChatSheet = true }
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
                }
            }
        }

        // Transient partner Room Chat / quick reaction preview pill when chat sheet is closed
        var lastRoomChatPreview by remember { mutableStateOf<RoomChatPreview?>(null) }
        val activePreview = roomChatState.transientPreview
        if (activePreview != null) {
            lastRoomChatPreview = activePreview
        }
        val showPreviewPill = roomChatManager != null &&
            screenActiveSyncPlayGroup != null &&
            !showRoomChatSheet &&
            activePreview != null
        AnimatedVisibility(
            visible = showPreviewPill,
            enter = if (reducedMotion) {
                EnterTransition.None
            } else {
                fadeIn(tween(PcMotion.FadeFast, easing = PcMotion.EaseOut)) +
                    slideInVertically(tween(PcMotion.FadeStandard, easing = PcMotion.EaseOut)) {
                        -(it * 0.45f).roundToInt()
                    }
            },
            exit = if (reducedMotion) {
                ExitTransition.None
            } else {
                fadeOut(tween(PcMotion.FadeFast, easing = PcMotion.EaseIn)) +
                    slideOutVertically(tween(PcMotion.FadeFast, easing = PcMotion.EaseIn)) {
                        -(it * 0.45f).roundToInt()
                    }
            },
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = topPad + 6.dp, start = 18.dp, end = 18.dp),
        ) {
            (activePreview ?: lastRoomChatPreview)?.let { preview ->
                RoomChatPreviewPill(
                    preview = preview,
                    onClick = { showRoomChatSheet = true },
                )
            }
        }
        }
    }

    if (showRoomChatSheet && roomChatManager != null && screenActiveSyncPlayGroup != null) {
        RoomChatBottomSheet(
            state = roomChatState,
            onSendMessage = roomChatManager::sendMessage,
            onSendReaction = roomChatManager::sendReaction,
            onDismiss = { showRoomChatSheet = false },
        )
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
                val activeSubLabel = options.firstOrNull { it.index == selectedSub }?.title ?: "Active subtitle"
                TvSubtitlePickerDialog(
                    options = options,
                    selectedIndex = selectedSub,
                    activeTrackLabel = activeSubLabel,
                    newlyDownloadedIndex = state.newlyDownloadedSubtitleIndex,
                    subtitleOffsetSeconds = state.subtitleOffsetSeconds,
                    subtitleOffsetApplying = state.subtitleOffsetApplying,
                    subtitleOffsetError = state.subtitleOffsetError,
                    canSearchOnline = state.subtitleSearchAvailable &&
                        !currentSession.nowPlaying?.itemId.isNullOrBlank(),
                    searchOpen = state.subtitleSearchOpen,
                    searchLanguage = state.subtitleSearchLanguage,
                    searchLoading = state.subtitleSearchLoading,
                    searchError = state.subtitleSearchError,
                    searchResults = state.subtitleSearchResults,
                    downloadingSubtitleId = state.downloadingSubtitleId,
                    syncOpen = state.subtitleSyncOpen,
                    syncAutoBusy = state.subtitleAutoSyncBusy,
                    syncResultText = state.subtitleAutoSyncResultText,
                    syncSaveBusy = state.subtitleSaveBusy,
                    syncRestoreBusy = state.subtitleRestoreBusy,
                    syncHasBackup = state.subtitleHasBackup,
                    syncCanWriteFile = state.subtitleCanWriteFile,
                    syncCuesLoading = state.subtitleCuesLoading,
                    syncCuesError = state.subtitleCuesError,
                    syncCues = state.subtitleCues,
                    onSelectTrack = { idx ->
                        viewModel.closeSubtitleSearch()
                        viewModel.closeSubtitleSync()
                        activePicker = null
                        viewModel.setSubtitleStream(idx)
                    },
                    onAdjustSubtitleOffset = viewModel::adjustSubtitleOffset,
                    onResetSubtitleOffset = viewModel::resetSubtitleOffset,
                    onOpenSync = viewModel::openSubtitleSync,
                    onCloseSync = viewModel::closeSubtitleSync,
                    onAutoSync = viewModel::autoSyncSubtitle,
                    onSaveOffsetToFile = viewModel::saveSubtitleOffsetToFile,
                    onRestoreBackup = viewModel::restoreSubtitleBackup,
                    onRefreshCues = viewModel::refreshSubtitleCues,
                    onTapHeardItNowCue = viewModel::applyHeardItNowCue,
                    onOpenSearch = { lang -> viewModel.openSubtitleSearch(lang) },
                    onCloseSearch = { viewModel.closeSubtitleSearch() },
                    onDownloadSubtitle = { sub ->
                        // Keep the subtitle picker open on the refreshed track list so the newly
                        // downloaded track is immediately visible, marked "New", and active on TV.
                        viewModel.downloadRemoteSubtitle(sub)
                    },
                    onDismiss = {
                        viewModel.closeSubtitleSearch()
                        viewModel.closeSubtitleSync()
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
    endsAtText: String?,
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
                .then(
                    if (onOpenDetail != null) {
                        Modifier.pcPressScale(interactionSource = interactionSource, pressedScale = 0.97f)
                    } else {
                        Modifier
                    },
                )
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
            if (!endsAtText.isNullOrBlank()) {
                Text(
                    text = endsAtText,
                    color = colors.textFaint,
                    style = TabularNumStyle.copy(
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Normal,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (onOpenDetail != null) {
                val detailLinkInteraction = remember { MutableInteractionSource() }
                Row(
                    modifier = Modifier
                        .padding(top = 4.dp)
                        .pcPressScale(interactionSource = detailLinkInteraction, pressedScale = 0.95f)
                        .clip(RoundedCornerShape(6.dp))
                        .pcPointerHand()
                        .clickable(
                            role = Role.Button,
                            interactionSource = detailLinkInteraction,
                            indication = ripple(),
                            onClick = onOpenDetail,
                        )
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
    isScrubbing: Boolean,
    scrubPositionSeconds: Float,
    canSeek: Boolean,
    showRemainingTime: Boolean,
    chapters: List<WatchChapter>,
    trickplay: WatchTrickplayInfo?,
    tileCache: TrickplayTileCache,
    onScrubChange: (Float) -> Unit,
    onScrubCommit: () -> Unit,
    onToggleTimeMode: () -> Unit,
) {
    val colors = LocalPcColors.current
    val durationSec = durationSeconds.roundToLong().coerceAtLeast(0L)
    val durationMs = (durationSeconds * 1_000.0).roundToLong().coerceAtLeast(0L)
    val displayedSec = displayedPositionSeconds.roundToLong().coerceIn(0L, durationSec)
    val sliderMax = durationSeconds.toFloat().coerceAtLeast(1f)
    val sliderVal = displayedPositionSeconds.toFloat().coerceIn(0f, sliderMax)

    var barWidthPx by remember { mutableFloatStateOf(1f) }
    val previewPositionMs = (scrubPositionSeconds.toDouble() * 1_000.0).roundToLong().coerceIn(0L, durationMs)

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        if (isScrubbing && durationMs > 0L) {
            TvScrubPreviewPopup(
                positionMs = previewPositionMs,
                durationMs = durationMs,
                trickplay = trickplay,
                chapters = chapters,
                tileCache = tileCache,
                barWidthPx = barWidthPx,
            )
        }

        // Classic Material 3 thick split seek bar with playhead gap (pre-v2.7.0 look)
        Slider(
            value = sliderVal,
            onValueChange = onScrubChange,
            onValueChangeFinished = onScrubCommit,
            valueRange = 0f..sliderMax,
            enabled = canSeek && durationSec > 0L,
            colors = SliderDefaults.colors(
                thumbColor = colors.accent,
                activeTrackColor = colors.accent,
                inactiveTrackColor = colors.meterTrack,
                disabledThumbColor = colors.textFaint,
                disabledActiveTrackColor = colors.textFaint,
                disabledInactiveTrackColor = colors.meterTrack,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .onSizeChanged { barWidthPx = it.width.toFloat().coerceAtLeast(1f) },
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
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
    val reducedMotion = rememberReducedMotion()
    var lastActiveSeg by remember(itemId) { mutableStateOf<WatchMediaSegment?>(null) }
    if (activeSegment != null) {
        lastActiveSeg = activeSegment
    }

    AnimatedVisibility(
        visible = activeSegment != null,
        enter = if (reducedMotion) {
            EnterTransition.None
        } else {
            fadeIn(tween(PcMotion.FadeStandard, easing = PcMotion.EaseOut)) +
                slideInVertically(tween(PcMotion.FadeStandard, easing = PcMotion.EaseOut)) {
                    (it * 0.35f).roundToInt()
                } +
                expandVertically(animationSpec = PcMotion.gentleSpec(reducedMotion = false))
        },
        exit = if (reducedMotion) {
            ExitTransition.None
        } else {
            fadeOut(tween(PcMotion.FadeFast, easing = PcMotion.EaseIn)) +
                slideOutVertically(tween(PcMotion.FadeFast, easing = PcMotion.EaseIn)) {
                    (it * 0.35f).roundToInt()
                } +
                shrinkVertically(animationSpec = PcMotion.gentleSpec(reducedMotion = false))
        },
        modifier = Modifier.fillMaxWidth(),
        label = "tvSkipSegmentBanner",
    ) {
        val seg = activeSegment ?: lastActiveSeg
        if (seg != null) {
            val shape = RoundedCornerShape(PcDimens.RadiusMd)
            val skipInteraction = remember { MutableInteractionSource() }
            val skipPressed by skipInteraction.collectIsPressedAsState()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .pcPressScale(interactionSource = skipInteraction, pressedScale = 0.97f)
                    .height(44.dp)
                    .clip(shape)
                    .background(colors.accentSoft)
                    .tvRadialPressOverlay(pressed = skipPressed, color = colors.accent, maxAlpha = 0.20f)
                    .border(1.dp, colors.accent, shape)
                    .pcPointerHand()
                    .clickable(
                        role = Role.Button,
                        interactionSource = skipInteraction,
                        indication = ripple(),
                    ) { onSkip(seg) }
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
    onPreviousTrack: () -> Unit,
    onNextTrack: () -> Unit,
    onPreviousChapter: () -> Unit,
    onNextChapter: () -> Unit,
    onSeekRelative: (Double) -> Unit,
    onTogglePlayPause: () -> Unit,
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
            TvTransportIconButton(
                icon = Icons.Rounded.SkipPrevious,
                contentDescription = if (isChapter) "Previous chapter" else "Previous episode",
                onClick = if (isChapter) onPreviousChapter else onPreviousTrack,
                enabled = if (isChapter) session.canSeek && prevChapterTarget != null else true,
                tint = colors.text,
                iconSize = 26.dp,
                visualSize = 44.dp,
            )
        }

        TvTransportIconButton(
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

        TvTransportIconButton(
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
            TvTransportIconButton(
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
}

@Composable
private fun TvTransportIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    enabled: Boolean,
    tint: Color,
    iconSize: Dp,
    visualSize: Dp,
) {
    val colors = LocalPcColors.current
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val resolvedTint = if (enabled) tint else colors.textFaint

    Box(
        modifier = Modifier
            .size(48.dp)
            .pcPressScale(
                interactionSource = interactionSource,
                pressedScale = 0.92f,
                enabled = enabled,
            )
            .pcPointerHand(enabled = enabled)
            .clickable(
                enabled = enabled,
                role = Role.Button,
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(visualSize)
                .clip(CircleShape)
                .tvRadialPressOverlay(
                    pressed = enabled && pressed,
                    color = colors.accent,
                    maxAlpha = 0.26f,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = resolvedTint,
                modifier = Modifier.size(iconSize),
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
    val reducedMotion = rememberReducedMotion()
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    Box(
        modifier = Modifier
            .size(64.dp)
            .pcPressScale(interactionSource = interactionSource, pressedScale = 0.92f)
            .clip(CircleShape)
            .background(colors.accent)
            .tvRadialPressOverlay(pressed = pressed, color = colors.onAccent, maxAlpha = 0.22f)
            .pcPointerHand()
            .clickable(
                role = Role.Button,
                interactionSource = interactionSource,
                indication = ripple(),
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        AnimatedContent(
            targetState = isPaused,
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
            label = "tvRemotePlayPauseIcon",
        ) { paused ->
            Icon(
                imageVector = if (paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                contentDescription = if (paused) "Play" else "Pause",
                tint = colors.onAccent,
                modifier = Modifier.size(32.dp),
            )
        }
    }
}

private fun shortLanguageCode(
    rawLanguage: String?,
    displayTitle: String,
    fallback: String,
): String {
    val cleanLang = rawLanguage?.trim()?.lowercase(Locale.US).orEmpty()
    if (cleanLang.isNotEmpty() && cleanLang != "und" && cleanLang != "unknown") {
        val base = cleanLang.substringBefore('-').substringBefore('_')
        val code = when (base) {
            "en" -> "ENG"
            "hi" -> "HIN"
            "ja", "jp" -> "JPN"
            "es" -> "SPA"
            "fr" -> "FRE"
            "de" -> "GER"
            "ko" -> "KOR"
            "zh" -> "CHI"
            "it" -> "ITA"
            "pt" -> "POR"
            "ru" -> "RUS"
            "ar" -> "ARA"
            "ta" -> "TAM"
            "te" -> "TEL"
            else -> base.take(3).uppercase(Locale.US)
        }
        if (code.isNotEmpty()) return code
    }
    val firstWord = displayTitle.trim()
        .split(Regex("""[\s\-·|,()\[\]/]+"""))
        .firstOrNull { it.length >= 2 && it.all(Char::isLetter) && !it.equals("und", ignoreCase = true) }
    if (firstWord != null) {
        return when (firstWord.lowercase(Locale.US)) {
            "english" -> "ENG"
            "hindi" -> "HIN"
            "japanese" -> "JPN"
            "spanish" -> "SPA"
            "french" -> "FRE"
            "german" -> "GER"
            "korean" -> "KOR"
            "chinese", "mandarin" -> "CHI"
            "italian" -> "ITA"
            "portuguese" -> "POR"
            "russian" -> "RUS"
            "arabic" -> "ARA"
            "tamil" -> "TAM"
            "telugu" -> "TEL"
            else -> firstWord.take(3).uppercase(Locale.US)
        }
    }
    return fallback
}

@Composable
private fun TvUtilityRow(
    session: TvSessionResponse,
    subtitleSearchAvailable: Boolean,
    effectivePlaybackRate: Float,
    onOpenAudio: () -> Unit,
    onOpenSubtitles: () -> Unit,
    onOpenSpeed: () -> Unit,
    onStop: () -> Unit,
) {
    val audioEnabled = session.audioTracks.isNotEmpty() &&
        TvRemoteFormatters.supportsCommand(session, "SetAudioStreamIndex")
    val subtitlesEnabled = TvRemoteFormatters.supportsCommand(session, "SetSubtitleStreamIndex") &&
        (session.subtitleTracks.isNotEmpty() || subtitleSearchAvailable)
    val subtitleActive = (session.subtitleStreamIndex ?: -1) >= 0
    val showSpeed = TvRemoteFormatters.isPlaybackRateSupported(session)

    val activeAudioTrack = session.audioStreamIndex?.let { idx ->
        session.audioTracks.firstOrNull { it.index == idx }
    } ?: session.audioTracks.firstOrNull { it.isDefault } ?: session.audioTracks.firstOrNull()
    val audioLabel = if (activeAudioTrack != null) {
        shortLanguageCode(activeAudioTrack.language, activeAudioTrack.displayTitle, "Audio")
    } else {
        "Audio"
    }

    val activeSubTrack = session.subtitleStreamIndex?.takeIf { it >= 0 }?.let { idx ->
        session.subtitleTracks.firstOrNull { it.index == idx }
    }
    val subtitleLabel = if (!subtitleActive) {
        "Off"
    } else if (activeSubTrack != null) {
        shortLanguageCode(activeSubTrack.language, activeSubTrack.displayTitle, "On")
    } else {
        "On"
    }

    val speedLabel = WatchPlayerHelpers.formatSpeed(effectivePlaybackRate).replace('x', '×')

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TvUtilityCell(
            icon = Icons.Rounded.Audiotrack,
            label = audioLabel,
            contentDescription = "Audio track",
            enabled = audioEnabled,
            onClick = onOpenAudio,
            modifier = Modifier.weight(1f),
        )
        TvUtilityCell(
            icon = if (subtitleActive) Icons.Rounded.Subtitles else Icons.Rounded.SubtitlesOff,
            label = subtitleLabel,
            contentDescription = "Subtitles",
            enabled = subtitlesEnabled,
            onClick = onOpenSubtitles,
            modifier = Modifier.weight(1f),
        )
        if (showSpeed) {
            TvUtilityCell(
                icon = Icons.Rounded.Speed,
                label = speedLabel,
                contentDescription = "Playback speed",
                enabled = true,
                tabular = true,
                onClick = onOpenSpeed,
                modifier = Modifier.weight(1f),
            )
        }
        TvUtilityCell(
            icon = Icons.Rounded.Stop,
            label = "Stop",
            contentDescription = "Stop playback",
            enabled = true,
            onClick = onStop,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun TvUtilityCell(
    icon: ImageVector,
    label: String,
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tabular: Boolean = false,
) {
    val colors = LocalPcColors.current
    val interactionSource = remember { MutableInteractionSource() }
    val fg = if (enabled) colors.textDim else colors.textFaint
    Column(
        modifier = modifier
            .height(56.dp)
            .pcPressScale(
                interactionSource = interactionSource,
                pressedScale = 0.94f,
                enabled = enabled,
            )
            .clip(RoundedCornerShape(12.dp))
            .pcPointerHand(enabled = enabled)
            .clickable(
                enabled = enabled,
                role = Role.Button,
                interactionSource = interactionSource,
                indication = ripple(),
                onClick = onClick,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = fg,
            modifier = Modifier.size(20.dp),
        )
        Text(
            text = label,
            color = fg,
            style = if (tabular) {
                TabularNumStyle.copy(
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                )
            } else {
                LocalPcType.current.micro.copy(
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = fg,
                )
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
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
    val volDownEnabled = TvRemoteFormatters.supportsCommand(session, "VolumeDown")
    val muteEnabled = TvRemoteFormatters.supportsCommand(session, "ToggleMute")
    val volUpEnabled = TvRemoteFormatters.supportsCommand(session, "VolumeUp")
    val reportedLevel = session.volumeLevel

    PcCard(
        contentPadding = PaddingValues(horizontal = 16.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Volume",
                    color = colors.text,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                )
                val valueText = when {
                    session.isMuted -> "Muted"
                    reportedLevel != null -> "$reportedLevel%"
                    else -> null
                }
                if (valueText != null) {
                    RollingNumberText(
                        text = valueText,
                        color = colors.textDim,
                        style = TabularNumStyle.copy(
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Normal,
                        ),
                        label = "tvVolumePct",
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                TvGhostIconButton(
                    icon = Icons.Rounded.Remove,
                    contentDescription = "Volume down",
                    enabled = volDownEnabled,
                    onClick = onVolumeDown,
                )
                TvGhostIconButton(
                    icon = if (session.isMuted) {
                        Icons.AutoMirrored.Rounded.VolumeOff
                    } else {
                        Icons.AutoMirrored.Rounded.VolumeUp
                    },
                    contentDescription = if (session.isMuted) "Unmute" else "Mute",
                    enabled = muteEnabled,
                    onClick = onToggleMute,
                )
                TvGhostIconButton(
                    icon = Icons.Rounded.Add,
                    contentDescription = "Volume up",
                    enabled = volUpEnabled,
                    onClick = onVolumeUp,
                )
            }
        }
    }
}

@Composable
private fun TvGhostIconButton(
    icon: ImageVector,
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalPcColors.current
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .size(40.dp)
            .pcPressScale(
                interactionSource = interactionSource,
                pressedScale = 0.92f,
                enabled = enabled,
            )
            .clip(CircleShape)
            .pcPointerHand(enabled = enabled)
            .clickable(
                enabled = enabled,
                role = Role.Button,
                interactionSource = interactionSource,
                indication = ripple(),
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (enabled) colors.text else colors.textFaint,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun TvRoomRow(
    group: SyncPlayOpenGroup,
    voiceState: VoiceCallUiState,
    onJoinVoice: (() -> Unit)?,
    modifier: Modifier = Modifier,
    roomChatState: RoomChatUiState = RoomChatUiState(),
    onOpenRoomChat: (() -> Unit)? = null,
) {
    val colors = LocalPcColors.current
    val inThisRoomVoice = voiceState.isInRoom(group.groupId)
    val others = group.participants
        .filterNot { it.equals(voiceState.selfUserName, ignoreCase = true) }
        .map { SyncPlayHelpers.formatDisplayName(it) }
        .distinct()
    val titleText = if (others.isNotEmpty()) {
        "With ${others.joinToString(", ")}"
    } else {
        group.groupName.ifBlank { "Watching together" }
    }
    val stateLabel = when (group.parsedState) {
        SyncPlayGroupState.PLAYING -> "Playing"
        SyncPlayGroupState.PAUSED -> "Paused"
        SyncPlayGroupState.WAITING -> "Waiting"
        SyncPlayGroupState.IDLE -> "Idle"
    }
    val subtitleText = when {
        inThisRoomVoice -> "In voice"
        group.voicePeers.isNotEmpty() -> SyncPlayHelpers.formatVoicePresenceLabel(group.voicePeers) ?: stateLabel
        else -> stateLabel
    }
    val showJoinVoice = !voiceState.isActive && onJoinVoice != null
    val showChat = onOpenRoomChat != null
    val stackActionsBelow = showJoinVoice && showChat

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        PcSectionLabel(label = "Watching together")
        PcCard(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 36.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (group.participants.isNotEmpty()) {
                        SyncPlayAvatarStack(
                            group = group,
                            voiceState = voiceState,
                            avatarSize = 24.dp,
                            overlap = (-6).dp,
                        )
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = titleText,
                            color = colors.text,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = subtitleText,
                            color = colors.textDim,
                            fontSize = 12.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (!stackActionsBelow) {
                        if (showChat && onOpenRoomChat != null) {
                            RoomChatActionButton(
                                unreadCount = roomChatState.unreadCount,
                                connected = roomChatState.isConnected,
                                onClick = onOpenRoomChat,
                            )
                        } else if (showJoinVoice && onJoinVoice != null) {
                            SyncPlaySubtleActionButton(
                                label = "Join voice",
                                icon = Icons.Rounded.Mic,
                                onClick = onJoinVoice,
                            )
                        }
                    }
                }
                if (stackActionsBelow && onOpenRoomChat != null && onJoinVoice != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        RoomChatActionButton(
                            unreadCount = roomChatState.unreadCount,
                            connected = roomChatState.isConnected,
                            onClick = onOpenRoomChat,
                            label = "Room chat",
                            modifier = Modifier.weight(1f),
                        )
                        SyncPlaySubtleActionButton(
                            label = "Join voice",
                            icon = Icons.Rounded.Mic,
                            onClick = onJoinVoice,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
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
    val windowInfo = LocalPcWindowInfo.current

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = windowInfo.isCompact),
    ) {
        Column(
            modifier = Modifier
                .then(
                    if (windowInfo.isCompact) {
                        Modifier.fillMaxWidth()
                    } else {
                        Modifier.widthIn(max = 460.dp).fillMaxWidth().padding(horizontal = 24.dp)
                    },
                )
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
                            .pcHoverHighlight()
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
    activeTrackLabel: String,
    newlyDownloadedIndex: Int?,
    subtitleOffsetSeconds: Double,
    subtitleOffsetApplying: Boolean,
    subtitleOffsetError: String?,
    canSearchOnline: Boolean,
    searchOpen: Boolean,
    searchLanguage: String,
    searchLoading: Boolean,
    searchError: String?,
    searchResults: List<WatchRemoteSubtitle>,
    downloadingSubtitleId: String?,
    syncOpen: Boolean,
    syncAutoBusy: Boolean,
    syncResultText: String?,
    syncSaveBusy: Boolean,
    syncRestoreBusy: Boolean,
    syncHasBackup: Boolean,
    syncCanWriteFile: Boolean,
    syncCuesLoading: Boolean,
    syncCuesError: String?,
    syncCues: List<WatchSubtitleCue>,
    onSelectTrack: (Int) -> Unit,
    onAdjustSubtitleOffset: (Double) -> Unit,
    onResetSubtitleOffset: () -> Unit,
    onOpenSync: () -> Unit,
    onCloseSync: () -> Unit,
    onAutoSync: () -> Unit,
    onSaveOffsetToFile: () -> Unit,
    onRestoreBackup: () -> Unit,
    onRefreshCues: () -> Unit,
    onTapHeardItNowCue: (WatchSubtitleCue) -> Unit,
    onOpenSearch: (String) -> Unit,
    onCloseSearch: () -> Unit,
    onDownloadSubtitle: (WatchRemoteSubtitle) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val windowInfo = LocalPcWindowInfo.current
    val inSubView = searchOpen || syncOpen

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = windowInfo.isCompact),
    ) {
        Column(
            modifier = Modifier
                .then(
                    if (windowInfo.isCompact) {
                        Modifier.fillMaxWidth()
                    } else {
                        Modifier.widthIn(max = 520.dp).fillMaxWidth().padding(horizontal = 24.dp)
                    },
                )
                .clip(RoundedCornerShape(PcDimens.RadiusLg))
                .background(colors.surface)
                .border(0.5.dp, colors.hairline, RoundedCornerShape(PcDimens.RadiusLg))
                .padding(top = 16.dp, bottom = 12.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = if (inSubView) 12.dp else 20.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (inSubView) {
                    PcIconButton(
                        icon = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Back to subtitles",
                        onClick = {
                            if (searchOpen) onCloseSearch()
                            if (syncOpen) onCloseSync()
                        },
                        tint = colors.text,
                        iconSize = 20.dp,
                        visualSize = 36.dp,
                    )
                }
                Text(
                    text = when {
                        searchOpen -> "Search & download subtitles"
                        syncOpen -> "Subtitle sync"
                        else -> "Subtitles"
                    },
                    color = colors.text,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            if (syncOpen) {
                TvSubtitleSyncContent(
                    activeTrackLabel = activeTrackLabel,
                    offsetSeconds = subtitleOffsetSeconds,
                    applyingOffset = subtitleOffsetApplying,
                    offsetError = subtitleOffsetError,
                    autoSyncBusy = syncAutoBusy,
                    resultText = syncResultText,
                    saveBusy = syncSaveBusy,
                    restoreBusy = syncRestoreBusy,
                    hasBackup = syncHasBackup,
                    canWriteFile = syncCanWriteFile,
                    cuesLoading = syncCuesLoading,
                    cuesError = syncCuesError,
                    cues = syncCues,
                    onAdjustOffset = onAdjustSubtitleOffset,
                    onResetOffset = onResetSubtitleOffset,
                    onAutoSync = onAutoSync,
                    onSaveToFile = onSaveOffsetToFile,
                    onRestoreBackup = onRestoreBackup,
                    onRefreshCues = onRefreshCues,
                    onTapHeardItNowCue = onTapHeardItNowCue,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 460.dp)
                        .padding(horizontal = 16.dp),
                )
            } else if (searchOpen) {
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
                                itemsIndexed(searchResults, key = { _, it -> it.id }) { index, sub ->
                                    val isRecommended = index == 0
                                    val isHi = TvRemoteFormatters.isSubtitleHearingImpaired(sub)
                                    val downloading = downloadingSubtitleId == sub.id
                                    val meta = WatchPlayerHelpers.formatSubtitleMeta(sub)
                                    val itemShape = RoundedCornerShape(10.dp)
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(itemShape)
                                            .background(colors.surfaceRaised)
                                            .then(
                                                if (isRecommended) {
                                                    Modifier.border(0.75.dp, colors.accent.copy(alpha = 0.55f), itemShape)
                                                } else {
                                                    Modifier
                                                },
                                            )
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
                                            verticalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            if (isRecommended || sub.isHashMatch || isHi) {
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                                ) {
                                                    if (isRecommended) {
                                                        Box(
                                                            modifier = Modifier
                                                                .clip(RoundedCornerShape(PcDimens.RadiusPill))
                                                                .background(colors.accentSoft)
                                                                .padding(horizontal = 7.dp, vertical = 2.dp),
                                                        ) {
                                                            Text(
                                                                text = "Recommended",
                                                                color = colors.accent,
                                                                fontSize = 10.5.sp,
                                                                fontWeight = FontWeight.SemiBold,
                                                            )
                                                        }
                                                    }
                                                    if (sub.isHashMatch) {
                                                        Box(
                                                            modifier = Modifier
                                                                .clip(RoundedCornerShape(PcDimens.RadiusPill))
                                                                .background(colors.surface)
                                                                .border(0.5.dp, colors.hairline, RoundedCornerShape(PcDimens.RadiusPill))
                                                                .padding(horizontal = 7.dp, vertical = 2.dp),
                                                        ) {
                                                            Text(
                                                                text = "Exact match",
                                                                color = colors.textDim,
                                                                fontSize = 10.5.sp,
                                                                fontWeight = FontWeight.Medium,
                                                            )
                                                        }
                                                    }
                                                    if (isHi) {
                                                        Box(
                                                            modifier = Modifier
                                                                .clip(RoundedCornerShape(PcDimens.RadiusPill))
                                                                .background(colors.surface)
                                                                .border(0.5.dp, colors.hairline, RoundedCornerShape(PcDimens.RadiusPill))
                                                                .padding(horizontal = 6.dp, vertical = 2.dp),
                                                        ) {
                                                            Text(
                                                                text = "SDH",
                                                                color = colors.textDim,
                                                                fontSize = 10.sp,
                                                                fontWeight = FontWeight.Medium,
                                                            )
                                                        }
                                                    }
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
                                                tint = if (isRecommended || sub.isHashMatch) colors.accent else colors.textDim,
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
                        .heightIn(max = 260.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    options.forEachIndexed { idx, option ->
                        val selected = option.index == selectedIndex
                        val isNewTrack = newlyDownloadedIndex != null && option.index == newlyDownloadedIndex && option.index >= 0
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
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = option.title,
                                        color = if (selected) colors.text else colors.textDim,
                                        style = type.cardTitle.copy(
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                        ),
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    if (isNewTrack) {
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(PcDimens.RadiusPill))
                                                .background(colors.accentSoft)
                                                .padding(horizontal = 6.dp, vertical = 1.dp),
                                        ) {
                                            Text(
                                                text = "New",
                                                color = colors.accent,
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.SemiBold,
                                            )
                                        }
                                    }
                                }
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

                // Subtitle delay & sync tools control
                Spacer(modifier = Modifier.height(10.dp))
                TvSubtitleDelayPanel(
                    offsetSeconds = subtitleOffsetSeconds,
                    applying = subtitleOffsetApplying || syncAutoBusy || syncSaveBusy || syncRestoreBusy,
                    error = subtitleOffsetError,
                    enabled = selectedIndex >= 0,
                    canOpenSyncTools = canSearchOnline && selectedIndex >= 0,
                    onAdjust = onAdjustSubtitleOffset,
                    onReset = onResetSubtitleOffset,
                    onOpenSyncTools = onOpenSync,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )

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
private fun TvSubtitleDelayPanel(
    offsetSeconds: Double,
    applying: Boolean,
    error: String?,
    enabled: Boolean,
    canOpenSyncTools: Boolean,
    onAdjust: (Double) -> Unit,
    onReset: () -> Unit,
    onOpenSyncTools: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val hasOffset = kotlin.math.abs(offsetSeconds) >= 0.05
    val panelShape = RoundedCornerShape(PcDimens.RadiusMd)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(panelShape)
            .background(colors.bg)
            .border(0.5.dp, colors.hairline, panelShape)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "Subtitle sync",
                    color = colors.textDim,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                )
                if (applying) {
                    CircularProgressIndicator(
                        color = colors.accent,
                        strokeWidth = 1.8.dp,
                        modifier = Modifier.size(13.dp),
                    )
                }
                Text(
                    text = TvRemoteFormatters.formatSubtitleOffset(offsetSeconds),
                    color = if (hasOffset) colors.accent else colors.textDim,
                    style = TabularNumStyle.copy(
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                )
            }
            if (canOpenSyncTools) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(colors.accentSoft)
                        .border(0.5.dp, colors.accent.copy(alpha = 0.45f), RoundedCornerShape(8.dp))
                        .pcPointerHand()
                        .clickable(onClick = onOpenSyncTools)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.GraphicEq,
                        contentDescription = null,
                        tint = colors.accent,
                        modifier = Modifier.size(13.dp),
                    )
                    Text(
                        text = "Sync tools",
                        color = colors.accent,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Icon(
                        imageVector = Icons.Rounded.ChevronRight,
                        contentDescription = "Open subtitle sync tools",
                        tint = colors.accent,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TvDelayStepChip(
                label = "−5s",
                enabled = enabled,
                onClick = { onAdjust(-5.0) },
                modifier = Modifier.weight(1f),
            )
            TvDelayStepChip(
                label = "−0.5",
                enabled = enabled,
                onClick = { onAdjust(-0.5) },
                modifier = Modifier.weight(1f),
            )
            TvDelayStepChip(
                label = "−0.1",
                enabled = enabled,
                onClick = { onAdjust(-0.1) },
                modifier = Modifier.weight(1f),
            )
            TvDelayStepChip(
                label = "Reset",
                enabled = enabled && hasOffset,
                accent = hasOffset,
                onClick = onReset,
                modifier = Modifier.weight(1.1f),
            )
            TvDelayStepChip(
                label = "+0.1",
                enabled = enabled,
                onClick = { onAdjust(0.1) },
                modifier = Modifier.weight(1f),
            )
            TvDelayStepChip(
                label = "+0.5",
                enabled = enabled,
                onClick = { onAdjust(0.5) },
                modifier = Modifier.weight(1f),
            )
            TvDelayStepChip(
                label = "+5s",
                enabled = enabled,
                onClick = { onAdjust(5.0) },
                modifier = Modifier.weight(1f),
            )
        }

        if (!enabled) {
            Text(
                text = "Select a subtitle track to adjust sync",
                color = colors.textFaint,
                fontSize = 11.5.sp,
            )
        } else if (!error.isNullOrBlank()) {
            Text(
                text = error,
                color = colors.bad,
                fontSize = 11.5.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun TvSubtitleSyncContent(
    activeTrackLabel: String,
    offsetSeconds: Double,
    applyingOffset: Boolean,
    offsetError: String?,
    autoSyncBusy: Boolean,
    resultText: String?,
    saveBusy: Boolean,
    restoreBusy: Boolean,
    hasBackup: Boolean,
    canWriteFile: Boolean,
    cuesLoading: Boolean,
    cuesError: String?,
    cues: List<WatchSubtitleCue>,
    onAdjustOffset: (Double) -> Unit,
    onResetOffset: () -> Unit,
    onAutoSync: () -> Unit,
    onSaveToFile: () -> Unit,
    onRestoreBackup: () -> Unit,
    onRefreshCues: () -> Unit,
    onTapHeardItNowCue: (WatchSubtitleCue) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val anyFileOpBusy = autoSyncBusy || saveBusy || restoreBusy
    val offsetMs = (offsetSeconds * 1_000.0).roundToLong()
    val hasOffset = kotlin.math.abs(offsetSeconds) >= 0.05

    LazyColumn(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // 1. Auto-Sync with Audio (ffsubsync on server + live projector reload)
        item(key = "tv_sync_auto_card") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.bg)
                    .border(0.5.dp, colors.hairline, RoundedCornerShape(12.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = activeTrackLabel,
                        color = colors.text,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (canWriteFile) "External file" else "Live preview",
                        color = colors.textFaint,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }

                val canRunAutoSync = canWriteFile && !anyFileOpBusy
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(42.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            when {
                                autoSyncBusy -> colors.accentSoft
                                canRunAutoSync -> colors.accent
                                else -> colors.surfaceRaised
                            },
                        )
                        .pcPointerHand(enabled = canRunAutoSync)
                        .clickable(enabled = canRunAutoSync, onClick = onAutoSync)
                        .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    if (autoSyncBusy) {
                        CircularProgressIndicator(
                            color = colors.accent,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Syncing with audio…",
                            color = colors.accent,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.GraphicEq,
                            contentDescription = null,
                            tint = if (canRunAutoSync) colors.onAccent else colors.textFaint,
                            modifier = Modifier.size(17.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Auto-Sync with Audio",
                            color = if (canRunAutoSync) colors.onAccent else colors.textFaint,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }

                if (!canWriteFile) {
                    Text(
                        text = "Auto-sync and Save to .srt apply to external subtitle files on local HDD.",
                        color = colors.textFaint,
                        fontSize = 11.5.sp,
                    )
                }

                resultText?.takeIf { it.isNotBlank() }?.let { txt ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = null,
                            tint = colors.accent,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = txt,
                            color = colors.accent,
                            style = TabularNumStyle.copy(
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                            ),
                        )
                    }
                }

                if (!offsetError.isNullOrBlank()) {
                    Text(
                        text = offsetError,
                        color = colors.bad,
                        fontSize = 12.sp,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        // 2. Coarse + Fine nudges + Save to .srt / Undo (.orig)
        item(key = "tv_sync_nudge_card") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.bg)
                    .border(0.5.dp, colors.hairline, RoundedCornerShape(12.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "Projector offset",
                        color = colors.textDim,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (applyingOffset) {
                            CircularProgressIndicator(
                                color = colors.accent,
                                strokeWidth = 1.8.dp,
                                modifier = Modifier.size(13.dp),
                            )
                        }
                        Text(
                            text = WatchPlayerHelpers.formatSubtitleOffsetMs(offsetMs),
                            color = if (hasOffset) colors.accent else colors.text,
                            style = TabularNumStyle.copy(
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val steps = listOf(
                        "−5s" to -5.0,
                        "−0.5" to -0.5,
                        "−0.1" to -0.1,
                        "Reset" to 0.0,
                        "+0.1" to 0.1,
                        "+0.5" to 0.5,
                        "+5s" to 5.0,
                    )
                    steps.forEach { (label, deltaSec) ->
                        val isReset = deltaSec == 0.0
                        TvDelayStepChip(
                            label = label,
                            enabled = !anyFileOpBusy && (!isReset || hasOffset),
                            accent = isReset && hasOffset,
                            onClick = { if (isReset) onResetOffset() else onAdjustOffset(deltaSec) },
                            modifier = Modifier.weight(if (isReset) 1.1f else 1f),
                        )
                    }
                }

                if (canWriteFile || hasBackup) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (canWriteFile) {
                            val canSave = hasOffset && !anyFileOpBusy
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(38.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (canSave) colors.accentSoft else colors.surfaceRaised)
                                    .border(
                                        0.5.dp,
                                        if (canSave) colors.accent.copy(alpha = 0.5f) else colors.hairline,
                                        RoundedCornerShape(10.dp),
                                    )
                                    .pcPointerHand(enabled = canSave)
                                    .clickable(enabled = canSave, onClick = onSaveToFile)
                                    .padding(horizontal = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center,
                            ) {
                                if (saveBusy) {
                                    CircularProgressIndicator(
                                        color = colors.accent,
                                        strokeWidth = 2.dp,
                                        modifier = Modifier.size(14.dp),
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                }
                                Text(
                                    text = if (saveBusy) "Saving…" else "Save to .srt",
                                    color = if (canSave || saveBusy) colors.accent else colors.textFaint,
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }

                        if (hasBackup) {
                            val canRestore = !anyFileOpBusy
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(38.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(colors.warnSoft)
                                    .border(
                                        0.5.dp,
                                        colors.warn.copy(alpha = 0.45f),
                                        RoundedCornerShape(10.dp),
                                    )
                                    .pcPointerHand(enabled = canRestore)
                                    .clickable(enabled = canRestore, onClick = onRestoreBackup)
                                    .padding(horizontal = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center,
                            ) {
                                if (restoreBusy) {
                                    CircularProgressIndicator(
                                        color = colors.warn,
                                        strokeWidth = 2.dp,
                                        modifier = Modifier.size(14.dp),
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                }
                                Text(
                                    text = if (restoreBusy) "Restoring…" else "Undo (.orig)",
                                    color = colors.warn,
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                    }
                }
            }
        }

        // 3. "Heard it now" 1-tap cue picker
        item(key = "tv_sync_heard_header") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "Heard it now",
                        color = colors.textDim,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "Tap the spoken line to sync live on projector",
                        color = colors.textFaint,
                        fontSize = 11.5.sp,
                    )
                }
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .background(colors.surfaceRaised)
                        .pcPointerHand(enabled = !cuesLoading)
                        .clickable(enabled = !cuesLoading, onClick = onRefreshCues),
                    contentAlignment = Alignment.Center,
                ) {
                    if (cuesLoading) {
                        CircularProgressIndicator(
                            color = colors.accent,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(14.dp),
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "Refresh nearby lines",
                            tint = colors.textDim,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }

        if (cuesError != null) {
            item(key = "tv_sync_cues_error") {
                Text(
                    text = cuesError,
                    color = colors.bad,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
            }
        } else if (!cuesLoading && cues.isEmpty()) {
            item(key = "tv_sync_cues_empty") {
                Text(
                    text = "No nearby dialogue lines found around this timestamp.",
                    color = colors.textFaint,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
            }
        } else {
            items(cues, key = { "tv_cue:${it.index}:${it.startMs}" }) { cue ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.bg)
                        .border(0.5.dp, colors.hairline, RoundedCornerShape(10.dp))
                        .pcPointerHand(enabled = !anyFileOpBusy)
                        .clickable(enabled = !anyFileOpBusy) { onTapHeardItNowCue(cue) }
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(colors.surfaceRaised)
                            .padding(horizontal = 6.dp, vertical = 3.dp),
                    ) {
                        Text(
                            text = WatchPlayerHelpers.formatTimeMs(cue.startMs),
                            color = colors.textDim,
                            style = TabularNumStyle.copy(
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                            ),
                        )
                    }
                    Text(
                        text = cue.text,
                        color = colors.text,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Normal,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "Sync",
                        color = colors.accent,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

@Composable
private fun TvDelayStepChip(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    accent: Boolean = false,
) {
    val colors = LocalPcColors.current
    val shape = RoundedCornerShape(8.dp)
    val bg = when {
        !enabled -> colors.surfaceRaised.copy(alpha = 0.45f)
        accent -> colors.accentSoft
        else -> colors.surfaceRaised
    }
    val fg = when {
        !enabled -> colors.textFaint
        accent -> colors.accent
        else -> colors.text
    }
    val interactionSource = remember { MutableInteractionSource() }

    Box(
        modifier = modifier
            .height(36.dp)
            .clip(shape)
            .background(bg)
            .pcPointerHand(enabled = enabled)
            .clickable(
                enabled = enabled,
                role = Role.Button,
                interactionSource = interactionSource,
                indication = ripple(),
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = fg,
            style = TabularNumStyle.copy(
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
            ),
            maxLines = 1,
        )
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
    val windowInfo = LocalPcWindowInfo.current

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = windowInfo.isCompact),
    ) {
        Column(
            modifier = Modifier
                .then(
                    if (windowInfo.isCompact) {
                        Modifier.fillMaxWidth()
                    } else {
                        Modifier.widthIn(max = 400.dp).fillMaxWidth().padding(horizontal = 24.dp)
                    },
                )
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
                            .pcHoverHighlight()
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
