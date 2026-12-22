package com.neekhar.pccontrol.feature.watch.player

import android.app.PictureInPictureParams
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.graphics.Rect as AndroidRect
import android.media.AudioManager
import android.media.audiofx.LoudnessEnhancer
import android.util.Rational
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.FormatListBulleted
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AspectRatio
import androidx.compose.material.icons.rounded.Audiotrack
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.ChatBubble
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.Forward10
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Group
import androidx.compose.material.icons.rounded.HighQuality
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.OfflinePin
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.WbSunny
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import coil3.compose.AsyncImage
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import com.neekhar.pccontrol.core.platform.PipHostActivity
import com.neekhar.pccontrol.core.network.PcApiClient
import com.neekhar.pccontrol.core.theme.DarkPcColors
import com.neekhar.pccontrol.core.theme.TabularNumStyle
import com.neekhar.pccontrol.feature.tvremote.TvMediaControlController
import com.neekhar.pccontrol.feature.tvremote.TvRemoteViewModel
import com.neekhar.pccontrol.feature.tvremote.rememberSmartCastController
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayChipTone
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayConnectionStatus
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayGroupState
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayHelpers
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayPlayerCommand
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayStatusChip
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayUiState
import com.neekhar.pccontrol.feature.watch.voice.RoomChannelStatus
import com.neekhar.pccontrol.feature.watch.voice.RoomChatManager
import com.neekhar.pccontrol.feature.watch.voice.RoomChatPanelContent
import com.neekhar.pccontrol.feature.watch.voice.RoomChatPreview
import com.neekhar.pccontrol.feature.watch.voice.RoomChatPreviewPill
import com.neekhar.pccontrol.feature.watch.voice.RoomChatUiState
import com.neekhar.pccontrol.feature.watch.voice.RoomReactionId
import kotlinx.coroutines.flow.StateFlow
import com.neekhar.pccontrol.core.ui.HiddenPointerIcon
import com.neekhar.pccontrol.core.ui.LocalPcWindowInfo
import com.neekhar.pccontrol.core.ui.PcButton
import com.neekhar.pccontrol.core.ui.PcButtonVariant
import com.neekhar.pccontrol.core.ui.PcMotion
import com.neekhar.pccontrol.core.ui.RollingNumberText
import com.neekhar.pccontrol.core.ui.pcHoverHighlight
import com.neekhar.pccontrol.core.ui.pcPointerHand
import com.neekhar.pccontrol.core.ui.pcPressScale
import com.neekhar.pccontrol.core.ui.rememberReducedMotion
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import kotlin.math.roundToInt

private enum class GestureOverlayKind {
    BRIGHTNESS,
    VOLUME,
    SEEK_BACK,
    SEEK_FORWARD,
    ASPECT,
    SPEED,
}

private data class GestureOverlayState(
    val kind: GestureOverlayKind,
    val label: String,
    val fraction: Float? = null,
)

@OptIn(UnstableApi::class)
@Composable
fun WatchPlayerScreen(
    viewModel: WatchPlayerViewModel,
    activityProvider: () -> FragmentActivity?,
    isInPictureInPictureMode: Boolean,
    onBack: () -> Unit,
    onHandedOffToTv: () -> Unit,
    mediaStreamingClient: OkHttpClient? = null,
    tvRemoteViewModel: TvRemoteViewModel? = null,
    roomChatManager: RoomChatManager? = null,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val syncPlayState by viewModel.syncPlayState.collectAsStateWithLifecycle()
    val roomChatState: RoomChatUiState = if (roomChatManager != null) {
        roomChatManager.state.collectAsStateWithLifecycle().value
    } else {
        RoomChatUiState()
    }
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val windowInfo = LocalPcWindowInfo.current
    val reducedMotion = rememberReducedMotion()
    val scope = rememberCoroutineScope()
    val playerFocusRequester = remember { FocusRequester() }
    var exoAudioSessionId by remember { mutableIntStateOf(C.AUDIO_SESSION_ID_UNSET) }
    val latestOnBack by rememberUpdatedState(onBack)
    val latestOnHandedOff by rememberUpdatedState(onHandedOffToTv)
    val latestInPip by rememberUpdatedState(isInPictureInPictureMode)
    val latestState by rememberUpdatedState(state)
    val latestSyncPlayState by rememberUpdatedState(syncPlayState)
    var scheduledUnpauseJob by remember { mutableStateOf<Job?>(null) }
    val smartCast = rememberSmartCastController(
        tvRemoteViewModel = tvRemoteViewModel,
        onNoDevices = { msg -> viewModel.showCastMessage(msg) },
    )

    var interactionTick by remember { mutableIntStateOf(0) }
    var isScrubbing by remember { mutableStateOf(false) }
    var scrubPositionMs by remember { mutableLongStateOf(0L) }
    var hoverScrubPositionMs by remember { mutableStateOf<Long?>(null) }
    var isMouseActive by remember { mutableStateOf(false) }
    var isImmersiveFullscreen by rememberSaveable {
        mutableStateOf(windowInfo.isCompact && activityProvider()?.isInMultiWindowMode != true)
    }
    var videoSourceRect by remember { mutableStateOf<AndroidRect?>(null) }
    var gestureOverlay by remember { mutableStateOf<GestureOverlayState?>(null) }
    var gestureOverlayTick by remember { mutableIntStateOf(0) }
    var videoAspect by remember { mutableStateOf(16 to 9) }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    var exoTracksVersion by remember { mutableIntStateOf(0) }
    val attachedSidecarIdsState = remember { mutableStateOf<Set<String>>(emptySet()) }

    val audioManager = remember(context) {
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }

    // Suppress TV lock screen media controls while watching locally on this phone
    DisposableEffect(context) {
        val appCtx = context.applicationContext
        TvMediaControlController.setLocalWatchActive(appCtx, true)
        onDispose {
            TvMediaControlController.setLocalWatchActive(appCtx, false)
        }
    }

    // Bind active phone SyncPlay group to shared RoomChatManager
    LaunchedEffect(
        roomChatManager,
        syncPlayState.joined,
        syncPlayState.groupId,
        syncPlayState.groupName,
        state.title,
    ) {
        roomChatManager?.setRoomSource(
            sourceKey = RoomChatManager.SOURCE_PHONE_PLAYER,
            roomId = if (syncPlayState.joined) syncPlayState.groupId else null,
            roomName = if (syncPlayState.joined) {
                syncPlayState.groupName?.takeIf { it.isNotBlank() } ?: state.title.takeIf { it.isNotBlank() }
            } else {
                null
            },
        )
    }
    LaunchedEffect(syncPlayState.joined) {
        if (!syncPlayState.joined && state.activeSheet == WatchPlayerSheet.ROOM_CHAT) {
            viewModel.closeSheet()
        }
    }
    LaunchedEffect(roomChatManager, state.activeSheet) {
        roomChatManager?.setChatOpen(state.activeSheet == WatchPlayerSheet.ROOM_CHAT)
    }
    DisposableEffect(roomChatManager) {
        onDispose {
            roomChatManager?.setChatOpen(false)
            roomChatManager?.setRoomSource(RoomChatManager.SOURCE_PHONE_PLAYER, null)
        }
    }

    // Memory-safe LRU cache for Trickplay sprite sheets (evicted on item change or player exit)
    val trickplayCache = remember(state.jellyfinItemId, state.trickplay?.tileUrlTemplate, mediaStreamingClient) {
        TrickplayTileCache(httpClient = mediaStreamingClient)
    }
    DisposableEffect(trickplayCache) {
        onDispose { trickplayCache.clear() }
    }

    // Build ExoPlayer once for this player route
    val exoPlayer = remember(context, mediaStreamingClient) {
        val httpFactory: DataSource.Factory = if (mediaStreamingClient != null) {
            OkHttpDataSource.Factory(object : okhttp3.Call.Factory {
                override fun newCall(request: okhttp3.Request): okhttp3.Call {
                    val route = viewModel.directRoute
                    return if (route != null && request.url.toString() == route.first) {
                        route.second.stream(context, mediaStreamingClient, request)
                    } else mediaStreamingClient.newCall(request)
                }
            })
                .setUserAgent(PcApiClient.USER_AGENT)
        } else {
            DefaultHttpDataSource.Factory()
                .setUserAgent(PcApiClient.USER_AGENT)
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(15_000)
                .setReadTimeoutMs(30_000)
        }
        val dataSourceFactory = DefaultDataSource.Factory(context, httpFactory)
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 15_000,
                /* maxBufferMs = */ 50_000,
                /* bufferForPlaybackMs = */ 750,
                /* bufferForPlaybackAfterRebufferMs = */ 1_500,
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        ExoPlayer.Builder(
            context,
            DefaultRenderersFactory(context)
                .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
                .setEnableDecoderFallback(true),
        )
            .setLoadControl(loadControl)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .setAudioAttributes(audioAttrs, true)
            .setHandleAudioBecomingNoisy(true)
            .build()
    }

    // Listen to ExoPlayer state changes
    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    videoAspect = videoSize.width to videoSize.height
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                exoTracksVersion++
                val currentState = latestState
                if (currentState.isOffline) {
                    val embeddedTracks = extractEmbeddedTextTracks(tracks, attachedSidecarIdsState.value)
                    viewModel.onOfflineEmbeddedTextTracks(embeddedTracks)
                } else if (!currentState.isHls) {
                    val audioGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                    if (audioGroups.isNotEmpty()) {
                        val hasSupportedAudio = audioGroups.any { group ->
                            (0 until group.length).any { idx -> group.isTrackSupported(idx) }
                        }
                        if (!hasSupportedAudio) {
                            viewModel.onDirectPlayAudioUnsupported()
                        }
                    }
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                viewModel.onPlaybackProgress(
                    positionMs = exoPlayer.currentPosition,
                    bufferedMs = exoPlayer.bufferedPosition,
                    durationMs = if (exoPlayer.duration != C.TIME_UNSET) exoPlayer.duration else 0L,
                    isPlaying = exoPlayer.isPlaying,
                    isBuffering = playbackState == Player.STATE_BUFFERING,
                    isEnded = playbackState == Player.STATE_ENDED,
                )
                viewModel.onSyncPlayExoState(
                    isReady = playbackState == Player.STATE_READY,
                    isBuffering = playbackState == Player.STATE_BUFFERING,
                    isPlaying = exoPlayer.isPlaying,
                    positionMs = exoPlayer.currentPosition,
                )
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                viewModel.onPlaybackProgress(
                    positionMs = exoPlayer.currentPosition,
                    bufferedMs = exoPlayer.bufferedPosition,
                    durationMs = if (exoPlayer.duration != C.TIME_UNSET) exoPlayer.duration else 0L,
                    isPlaying = isPlaying,
                    isBuffering = exoPlayer.playbackState == Player.STATE_BUFFERING,
                    isEnded = exoPlayer.playbackState == Player.STATE_ENDED,
                )
                viewModel.onSyncPlayExoState(
                    isReady = exoPlayer.playbackState == Player.STATE_READY,
                    isBuffering = exoPlayer.playbackState == Player.STATE_BUFFERING,
                    isPlaying = isPlaying,
                    positionMs = exoPlayer.currentPosition,
                )
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                viewModel.onPlaybackProgress(
                    positionMs = exoPlayer.currentPosition,
                    bufferedMs = exoPlayer.bufferedPosition,
                    durationMs = if (exoPlayer.duration != C.TIME_UNSET) exoPlayer.duration else 0L,
                    isPlaying = exoPlayer.isPlaying,
                    isBuffering = exoPlayer.playbackState == Player.STATE_BUFFERING,
                    isEnded = exoPlayer.playbackState == Player.STATE_ENDED,
                )
            }

            override fun onPlayerError(error: PlaybackException) {
                viewModel.onPlayerError(error.message ?: error.errorCodeName)
            }

            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                exoAudioSessionId = audioSessionId
            }
        }
        exoAudioSessionId = exoPlayer.audioSessionId
        exoPlayer.addListener(listener)
        onDispose {
            scheduledUnpauseJob?.cancel()
            val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
            val ended = exoPlayer.playbackState == Player.STATE_ENDED || latestState.isEnded
            viewModel.reportStopSync(
                explicitPositionMs = pos.takeIf { it > 0L },
                completed = ended,
            )
            exoPlayer.removeListener(listener)
            exoPlayer.release()
        }
    }

    // Pause when backgrounded unless in PiP
    DisposableEffect(lifecycleOwner, exoPlayer) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && !latestInPip) {
                val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
                val ended = exoPlayer.playbackState == Player.STATE_ENDED || latestState.isEnded
                exoPlayer.pause()
                viewModel.reportStopSync(
                    explicitPositionMs = pos.takeIf { it > 0L },
                    completed = ended,
                )
            } else if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.onSyncPlayConnectivityCheck()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    // Keep-screen-on, phone landscape lock (skipped on DeX/multi-window), and clean restore on exit
    DisposableEffect(Unit) {
        val activity = activityProvider()
        val prevOrientation = activity?.requestedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        val lockLandscape = activity != null && windowInfo.isCompact && !activity.isInMultiWindowMode
        if (activity != null) {
            if (lockLandscape) {
                activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            val act = activityProvider() ?: activity
            if (act != null) {
                (act as? PipHostActivity)?.updateAutoPip(
                    enabled = false,
                    isPlaying = null,
                    sourceRectHint = null,
                    onTogglePlayPause = null,
                )
                act.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                val lp = act.window.attributes
                if (lp.screenBrightness >= 0f) {
                    lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                    act.window.attributes = lp
                }
                val controller = WindowCompat.getInsetsController(act.window, act.window.decorView)
                controller.show(WindowInsetsCompat.Type.systemBars())
                if (lockLandscape) {
                    act.requestedOrientation = prevOrientation
                }
            }
        }
    }

    // Sync immersive system bars with fullscreen toggle state
    LaunchedEffect(isImmersiveFullscreen, isInPictureInPictureMode) {
        val activity = activityProvider() ?: return@LaunchedEffect
        val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (isImmersiveFullscreen && !isInPictureInPictureMode) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    val togglePlayPause: () -> Unit = {
        if (latestSyncPlayState.joined) {
            viewModel.requestSyncPlayTogglePlayPause()
        } else if (latestState.isEnded) {
            exoPlayer.seekTo(0L)
            exoPlayer.play()
        } else if (exoPlayer.isPlaying) {
            exoPlayer.pause()
        } else {
            exoPlayer.play()
        }
        interactionTick++
    }

    // Apply incoming SyncPlay scheduled commands & drift nudges directly to ExoPlayer
    LaunchedEffect(viewModel, exoPlayer) {
        viewModel.syncPlayCommands.collect { cmd ->
            when (cmd) {
                is SyncPlayPlayerCommand.SwitchItem -> {
                    scheduledUnpauseJob?.cancel()
                    scheduledUnpauseJob = null
                }
                is SyncPlayPlayerCommand.ScheduleUnpause -> {
                    scheduledUnpauseJob?.cancel()
                    scheduledUnpauseJob = null
                    val targetPos = cmd.positionMs.coerceAtLeast(0L)
                    if (cmd.delayMs > 0L) {
                        exoPlayer.pause()
                        if (kotlin.math.abs(exoPlayer.currentPosition - targetPos) > 250L) {
                            exoPlayer.seekTo(targetPos)
                        }
                        scheduledUnpauseJob = scope.launch {
                            delay(cmd.delayMs)
                            exoPlayer.play()
                        }
                    } else {
                        if (kotlin.math.abs(exoPlayer.currentPosition - targetPos) > 250L) {
                            exoPlayer.seekTo(targetPos)
                        }
                        exoPlayer.play()
                    }
                }
                is SyncPlayPlayerCommand.PauseAt -> {
                    scheduledUnpauseJob?.cancel()
                    scheduledUnpauseJob = null
                    exoPlayer.pause()
                    cmd.positionMs?.let { targetPos ->
                        val safe = targetPos.coerceAtLeast(0L)
                        if (kotlin.math.abs(exoPlayer.currentPosition - safe) > 250L) {
                            exoPlayer.seekTo(safe)
                        }
                    }
                }
                is SyncPlayPlayerCommand.SeekAndPause -> {
                    scheduledUnpauseJob?.cancel()
                    scheduledUnpauseJob = null
                    val safe = cmd.positionMs.coerceAtLeast(0L)
                    exoPlayer.pause()
                    exoPlayer.seekTo(safe)
                    viewModel.onSyncPlaySeekApplied(
                        isReady = exoPlayer.playbackState == Player.STATE_READY,
                        positionMs = safe,
                    )
                }
                is SyncPlayPlayerCommand.LocalCatchUpSeek -> {
                    val safe = cmd.positionMs.coerceAtLeast(0L)
                    exoPlayer.seekTo(safe)
                    if (cmd.ensurePlaying && !exoPlayer.isPlaying) {
                        exoPlayer.play()
                    }
                    viewModel.onSyncPlaySeekApplied(
                        isReady = exoPlayer.playbackState == Player.STATE_READY,
                        positionMs = safe,
                    )
                }
                is SyncPlayPlayerCommand.SetDriftSpeed -> {
                    exoPlayer.playbackParameters = PlaybackParameters(cmd.speed, 1.0f)
                }
            }
        }
    }

    // Keep host activity auto-PiP, remote Play/Pause actions, aspect ratio & source rect synced
    LaunchedEffect(state.isPlaying, state.loading, state.error, videoAspect, videoSourceRect) {
        val pipHost = activityProvider() as? PipHostActivity ?: return@LaunchedEffect
        val canPip = !state.loading && state.error == null
        pipHost.updateAutoPip(
            enabled = state.isPlaying && canPip,
            aspectWidth = videoAspect.first,
            aspectHeight = videoAspect.second,
            isPlaying = if (canPip) state.isPlaying else null,
            sourceRectHint = videoSourceRect,
            onTogglePlayPause = togglePlayPause,
        )
    }

    // Handle TV handoff exit, sleep timer pause, and auto-close on completion events
    LaunchedEffect(viewModel) {
        viewModel.events.collect { ev ->
            when (ev) {
                is WatchPlayerEvent.HandedOffToTv -> {
                    exoPlayer.pause()
                    latestOnHandedOff()
                }
                is WatchPlayerEvent.SleepTimerPause -> {
                    scheduledUnpauseJob?.cancel()
                    exoPlayer.pause()
                }
                is WatchPlayerEvent.PlaybackCompleted -> {
                    scheduledUnpauseJob?.cancel()
                    exoPlayer.pause()
                    viewModel.leaveSyncPlayGroup(showToast = false)
                    latestOnBack()
                }
            }
        }
    }

    // Audio Boost via Android LoudnessEnhancer (attached to ExoPlayer's audio session)
    DisposableEffect(exoAudioSessionId, state.audioBoostDb) {
        val sessionId = exoAudioSessionId
        val boostDb = state.audioBoostDb
        val enhancer: LoudnessEnhancer? = if (
            boostDb > 0 &&
            sessionId != C.AUDIO_SESSION_ID_UNSET &&
            sessionId != 0
        ) {
            runCatching {
                LoudnessEnhancer(sessionId).apply {
                    setTargetGain(boostDb * 100) // millibels (100 mB = 1 dB)
                    enabled = true
                }
            }.getOrNull()
        } else {
            null
        }
        onDispose {
            runCatching {
                enhancer?.enabled = false
                enhancer?.release()
            }
        }
    }

    // Keep keyboard focus on player canvas for DeX keyboard shortcuts
    LaunchedEffect(state.activeSheet, state.loading) {
        if (!state.loading && state.activeSheet == WatchPlayerSheet.NONE) {
            runCatching { playerFocusRequester.requestFocus() }
        }
    }

    // Load MediaItem whenever streamUri or streamVersion changes
    // Text/VTT/SRT sidecars are rendered in-memory via WatchSubtitleOverlay (zero reload on track switch
    // or offset nudge, immune to Media3 1.8.0 SubtitleExtractor rewind drops, zero SyncPlay buffering).
    LaunchedEffect(state.streamUri, state.streamVersion) {
        val uriStr = state.streamUri?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        attachedSidecarIdsState.value = emptySet()
        val mediaItemBuilder = MediaItem.Builder()
            .setUri(uriStr)
        if (state.isHls) {
            mediaItemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
        }
        exoPlayer.setMediaItem(mediaItemBuilder.build(), state.startPositionMs.coerceAtLeast(0L))
        val initSpeed = if (syncPlayState.joined) syncPlayState.driftSpeed else state.playbackSpeed
        exoPlayer.playbackParameters = PlaybackParameters(initSpeed, 1.0f)
        exoPlayer.playWhenReady = state.autoPlayOnLoad
        exoPlayer.prepare()
    }

    // Sync playback speed (SyncPlay drift speed takes precedence while joined)
    LaunchedEffect(state.playbackSpeed, syncPlayState.joined, syncPlayState.driftSpeed) {
        val targetSpeed = if (syncPlayState.joined) syncPlayState.driftSpeed else state.playbackSpeed
        exoPlayer.playbackParameters = PlaybackParameters(targetSpeed, 1.0f)
    }

    // Apply subtitle track selection to ExoPlayer (disabled when in-memory WebVTT overlay owns rendering)
    LaunchedEffect(state.selectedSubtitleId, state.overlaySubtitleActive, state.subtitleTracks, exoTracksVersion) {
        applySubtitleSelection(
            player = exoPlayer,
            selectedSubtitleId = if (state.overlaySubtitleActive) null else state.selectedSubtitleId,
            subtitleTracks = state.subtitleTracks,
            attachedSidecarIds = attachedSidecarIdsState.value,
        )
    }

    // Apply in-place audio track selection for Direct/Offline streams
    LaunchedEffect(state.selectedAudioIndex, state.isHls, exoTracksVersion) {
        if (!state.isHls && state.selectedAudioIndex != null) {
            applyDirectAudioSelection(exoPlayer, state.selectedAudioIndex!!, state.audioTracks)
        }
    }

    // Poll ExoPlayer position every 500ms only while playing or buffering (0 wakeups while paused;
    // seeks, pauses, and state changes emit immediately from Player.Listener above).
    LaunchedEffect(exoPlayer, state.streamUri, state.isPlaying, state.isBuffering) {
        if (state.streamUri == null) return@LaunchedEffect
        val shouldTick = state.isPlaying || state.isBuffering ||
            exoPlayer.isPlaying || exoPlayer.playbackState == Player.STATE_BUFFERING
        while (true) {
            val dur = if (exoPlayer.duration != C.TIME_UNSET) exoPlayer.duration else 0L
            val curPos = exoPlayer.currentPosition
            val isPlay = exoPlayer.isPlaying
            val isBuf = exoPlayer.playbackState == Player.STATE_BUFFERING
            viewModel.onPlaybackProgress(
                positionMs = curPos,
                bufferedMs = exoPlayer.bufferedPosition,
                durationMs = dur,
                isPlaying = isPlay,
                isBuffering = isBuf,
                isEnded = exoPlayer.playbackState == Player.STATE_ENDED,
            )
            viewModel.onSyncPlayPositionTick(
                positionMs = curPos,
                durationMs = dur,
                isPlaying = isPlay,
                isBuffering = isBuf,
                isScrubbing = isScrubbing,
            )
            if (!shouldTick && !isPlay && !isBuf) break
            delay(500L)
        }
    }

    // Auto-hide HUD 3.5s after last interaction while playing (paused while scrubbing or hovering seekbar)
    LaunchedEffect(
        state.controlsVisible,
        state.isPlaying,
        isScrubbing,
        hoverScrubPositionMs != null,
        state.activeSheet,
        interactionTick,
    ) {
        if (state.controlsVisible &&
            state.isPlaying &&
            !isScrubbing &&
            hoverScrubPositionMs == null &&
            state.activeSheet == WatchPlayerSheet.NONE
        ) {
            delay(3_500L)
            viewModel.setControlsVisible(false)
        }
    }

    // Auto-clear gesture overlay pill
    LaunchedEffect(gestureOverlayTick) {
        if (gestureOverlay != null) {
            delay(900L)
            gestureOverlay = null
        }
    }

    val exitPlayer: (leaveSyncPlay: Boolean) -> Unit = { leaveSyncPlay ->
        scheduledUnpauseJob?.cancel()
        val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
        val ended = exoPlayer.playbackState == Player.STATE_ENDED || latestState.isEnded
        exoPlayer.pause()
        if (leaveSyncPlay) {
            viewModel.leaveSyncPlayGroup(showToast = false)
        }
        viewModel.reportStopSync(
            explicitPositionMs = pos.takeIf { it > 0L },
            completed = ended,
        )
        latestOnBack()
    }

    BackHandler {
        when {
            state.activeSheet != WatchPlayerSheet.NONE -> viewModel.closeSheet()
            state.isLocked -> viewModel.toggleLock()
            else -> exitPlayer(true)
        }
    }

    val bumpHud: () -> Unit = {
        interactionTick++
    }

    val seekByMs: (Long) -> Unit = { deltaMs ->
        val dur = state.durationMs.takeIf { it > 0L } ?: state.runtimeMs
        val target = (exoPlayer.currentPosition + deltaMs).coerceIn(
            0L,
            if (dur > 0L) dur else Long.MAX_VALUE,
        )
        if (latestSyncPlayState.joined) {
            viewModel.requestSyncPlaySeek(target)
        } else {
            exoPlayer.seekTo(target)
            viewModel.onUserSeek(target)
        }
        gestureOverlay = GestureOverlayState(
            kind = if (deltaMs < 0) GestureOverlayKind.SEEK_BACK else GestureOverlayKind.SEEK_FORWARD,
            label = if (deltaMs < 0) "-10s" else "+10s",
        )
        gestureOverlayTick++
        bumpHud()
    }

    val enterPip: () -> Unit = {
        val act = activityProvider()
        val pipHost = act as? PipHostActivity
        if (pipHost != null) {
            pipHost.enterPipNow()
        } else if (act != null && act.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            val w = videoAspect.first.coerceAtLeast(1)
            val h = videoAspect.second.coerceAtLeast(1)
            val ratio = (w.toFloat() / h.toFloat()).coerceIn(0.42f, 2.35f)
            val rational = Rational((ratio * 100f).roundToInt(), 100)
            runCatching {
                act.enterPictureInPictureMode(
                    PictureInPictureParams.Builder()
                        .setAspectRatio(rational)
                        .build(),
                )
            }
        }
    }

    val hideCursor = isMouseActive &&
        !isInPictureInPictureMode &&
        !state.controlsVisible &&
        state.isPlaying &&
        !isScrubbing &&
        hoverScrubPositionMs == null &&
        state.activeSheet == WatchPlayerSheet.NONE

    var pendingMouseClickJob by remember { mutableStateOf<Job?>(null) }
    var lastMouseClickMs by remember { mutableLongStateOf(0L) }

    // True black canvas (docs/DESIGN.md)
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .focusRequester(playerFocusRequester)
            .focusable()
            .onPreviewKeyEvent { keyEvent ->
                if (keyEvent.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                if (isInPictureInPictureMode || latestState.loading || latestState.error != null) {
                    return@onPreviewKeyEvent false
                }
                if (keyEvent.key == Key.Escape) {
                    when {
                        latestState.activeSheet != WatchPlayerSheet.NONE -> {
                            viewModel.closeSheet()
                            true
                        }
                        isImmersiveFullscreen -> {
                            isImmersiveFullscreen = false
                            bumpHud()
                            true
                        }
                        else -> false
                    }
                } else if (latestState.isLocked || latestState.activeSheet != WatchPlayerSheet.NONE) {
                    false
                } else {
                    when (keyEvent.key) {
                        Key.Spacebar, Key.K, Key.MediaPlayPause -> {
                            togglePlayPause()
                            viewModel.setControlsVisible(true)
                            bumpHud()
                            true
                        }
                        Key.DirectionLeft, Key.J -> {
                            seekByMs(-10_000L)
                            true
                        }
                        Key.DirectionRight, Key.L -> {
                            seekByMs(10_000L)
                            true
                        }
                        Key.Zero, Key.One, Key.Two, Key.Three, Key.Four,
                        Key.Five, Key.Six, Key.Seven, Key.Eight, Key.Nine -> {
                            val digit = when (keyEvent.key) {
                                Key.Zero -> 0
                                Key.One -> 1
                                Key.Two -> 2
                                Key.Three -> 3
                                Key.Four -> 4
                                Key.Five -> 5
                                Key.Six -> 6
                                Key.Seven -> 7
                                Key.Eight -> 8
                                else -> 9
                            }
                            val dur = latestState.durationMs.takeIf { it > 0L } ?: latestState.runtimeMs
                            if (dur > 0L) {
                                val target = (dur * (digit * 0.1f)).toLong().coerceIn(0L, dur)
                                if (latestSyncPlayState.joined) {
                                    viewModel.requestSyncPlaySeek(target)
                                } else {
                                    exoPlayer.seekTo(target)
                                    viewModel.onUserSeek(target)
                                }
                                viewModel.setControlsVisible(true)
                                bumpHud()
                                true
                            } else {
                                false
                            }
                        }
                        Key.LeftBracket, Key.RightBracket -> {
                            val opts = WatchPlayerHelpers.SPEED_OPTIONS
                            val curIdx = opts.indexOfFirst { kotlin.math.abs(it - latestState.playbackSpeed) < 0.01f }
                                .takeIf { it >= 0 } ?: opts.indexOf(1.0f).coerceAtLeast(0)
                            val nextIdx = if (keyEvent.key == Key.RightBracket) {
                                (curIdx + 1).coerceAtMost(opts.lastIndex)
                            } else {
                                (curIdx - 1).coerceAtLeast(0)
                            }
                            val nextSpeed = opts[nextIdx]
                            viewModel.selectPlaybackSpeed(nextSpeed)
                            gestureOverlay = GestureOverlayState(
                                kind = GestureOverlayKind.SPEED,
                                label = WatchPlayerHelpers.formatSpeed(nextSpeed),
                            )
                            gestureOverlayTick++
                            bumpHud()
                            true
                        }
                        Key.N -> {
                            if (latestState.nextEpisode != null) {
                                viewModel.playNextEpisodeNow()
                                bumpHud()
                                true
                            } else {
                                false
                            }
                        }
                        Key.P -> {
                            enterPip()
                            true
                        }
                        Key.DirectionUp -> {
                            val maxVol = audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15
                            val curVol = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 7
                            val nextVol = (curVol + 1).coerceAtMost(maxVol)
                            audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, nextVol, 0)
                            val frac = if (maxVol > 0) nextVol.toFloat() / maxVol.toFloat() else 0f
                            gestureOverlay = GestureOverlayState(
                                kind = GestureOverlayKind.VOLUME,
                                label = "${(frac * 100f).roundToInt()}%",
                                fraction = frac,
                            )
                            gestureOverlayTick++
                            true
                        }
                        Key.DirectionDown -> {
                            val maxVol = audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15
                            val curVol = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 7
                            val nextVol = (curVol - 1).coerceAtLeast(0)
                            audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, nextVol, 0)
                            val frac = if (maxVol > 0) nextVol.toFloat() / maxVol.toFloat() else 0f
                            gestureOverlay = GestureOverlayState(
                                kind = GestureOverlayKind.VOLUME,
                                label = "${(frac * 100f).roundToInt()}%",
                                fraction = frac,
                            )
                            gestureOverlayTick++
                            true
                        }
                        Key.F -> {
                            isImmersiveFullscreen = !isImmersiveFullscreen
                            viewModel.setControlsVisible(true)
                            bumpHud()
                            true
                        }
                        Key.S -> {
                            val seg = latestState.activeSegment
                            if (seg != null) {
                                val dur = latestState.durationMs.takeIf { it > 0L } ?: latestState.runtimeMs
                                val target = if (dur > 0L) seg.endMs.coerceIn(0L, dur) else seg.endMs.coerceAtLeast(0L)
                                if (latestSyncPlayState.joined) {
                                    viewModel.requestSyncPlaySeek(target)
                                } else {
                                    exoPlayer.seekTo(target)
                                    viewModel.onUserSeek(target)
                                }
                                bumpHud()
                                true
                            } else {
                                false
                            }
                        }
                        Key.C -> {
                            viewModel.toggleCaptions()
                            bumpHud()
                            true
                        }
                        Key.M -> {
                            audioManager?.adjustStreamVolume(
                                AudioManager.STREAM_MUSIC,
                                AudioManager.ADJUST_TOGGLE_MUTE,
                                0,
                            )
                            val maxVol = audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15
                            val curVol = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
                            val muted = audioManager?.isStreamMute(AudioManager.STREAM_MUSIC) == true || curVol == 0
                            val frac = if (muted || maxVol <= 0) 0f else curVol.toFloat() / maxVol.toFloat()
                            gestureOverlay = GestureOverlayState(
                                kind = GestureOverlayKind.VOLUME,
                                label = if (muted) "Muted" else "${(frac * 100f).roundToInt()}%",
                                fraction = frac,
                            )
                            gestureOverlayTick++
                            true
                        }
                        else -> false
                    }
                }
            }
            .onSizeChanged { containerSize = it }
            .pointerHoverIcon(if (hideCursor) HiddenPointerIcon else PointerIcon.Default)
            // Global mouse hover/scroll observer (Initial pass: shows HUD on hover, wheel adjusts volume,
            // never interferes with touch events on phones)
            .pointerInput(audioManager, isInPictureInPictureMode) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val firstChange = event.changes.firstOrNull() ?: continue
                        if (firstChange.type == PointerType.Touch) {
                            if (isMouseActive) isMouseActive = false
                            continue
                        }
                        if (firstChange.type != PointerType.Mouse || isInPictureInPictureMode) continue

                        when (event.type) {
                            PointerEventType.Enter,
                            PointerEventType.Move,
                            -> {
                                if (!isMouseActive) isMouseActive = true
                                if (!latestState.controlsVisible) {
                                    viewModel.setControlsVisible(true)
                                }
                                bumpHud()
                            }

                            PointerEventType.Exit -> {
                                hoverScrubPositionMs = null
                            }

                            PointerEventType.Scroll -> {
                                if (!latestState.isLocked &&
                                    latestState.activeSheet == WatchPlayerSheet.NONE &&
                                    !latestState.loading &&
                                    latestState.error == null
                                ) {
                                    val deltaY = firstChange.scrollDelta.y
                                    if (deltaY != 0f) {
                                        firstChange.consume()
                                        val maxVol = audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15
                                        val curVol = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 7
                                        val nextVol = WatchPlayerHelpers.computeWheelVolume(curVol, maxVol, deltaY)
                                        audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, nextVol, 0)
                                        val frac = if (maxVol > 0) nextVol.toFloat() / maxVol.toFloat() else 0f
                                        gestureOverlay = GestureOverlayState(
                                            kind = GestureOverlayKind.VOLUME,
                                            label = "${(frac * 100f).roundToInt()}%",
                                            fraction = frac,
                                        )
                                        gestureOverlayTick++
                                    }
                                }
                            }
                        }
                    }
                }
            },
    ) {
        // 1. Native Media3 Video Surface + Native WebVTT/SRT Subtitle Renderer
        val videoSurfaceModifier = when (state.aspectMode) {
            PlayerAspectMode.RATIO_16_9 -> Modifier
                .align(Alignment.Center)
                .fillMaxHeight()
                .aspectRatio(16f / 9f, matchHeightConstraintsFirst = true)
            else -> Modifier.fillMaxSize()
        }
        val targetResizeMode = when (state.aspectMode) {
            PlayerAspectMode.FIT -> AspectRatioFrameLayout.RESIZE_MODE_FIT
            PlayerAspectMode.FILL -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            PlayerAspectMode.RATIO_16_9 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
        }
        val subTextSize = WatchPlayerHelpers.subtitleFractionalTextSize(state.subtitleFontSize)
        val subBgAlpha = state.subtitleBgOpacity.coerceIn(0, 255)
        AndroidView(
            modifier = videoSurfaceModifier
                .onGloballyPositioned { coords ->
                    val b = coords.boundsInWindow()
                    if (b.width > 0f && b.height > 0f) {
                        videoSourceRect = AndroidRect(
                            b.left.roundToInt(),
                            b.top.roundToInt(),
                            b.right.roundToInt(),
                            b.bottom.roundToInt(),
                        )
                    }
                },
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = false
                    resizeMode = targetResizeMode
                    setShutterBackgroundColor(AndroidColor.BLACK)
                    subtitleView?.apply {
                        setStyle(
                            CaptionStyleCompat(
                                AndroidColor.WHITE,
                                AndroidColor.argb(subBgAlpha, 0, 0, 0),
                                AndroidColor.TRANSPARENT,
                                CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW,
                                AndroidColor.BLACK,
                                null,
                            ),
                        )
                        setApplyEmbeddedStyles(false)
                        setApplyEmbeddedFontSizes(false)
                        setFractionalTextSize(subTextSize)
                    }
                    player = exoPlayer
                }
            },
            update = { view ->
                if (view.player !== exoPlayer) {
                    view.player = exoPlayer
                }
                if (view.resizeMode != targetResizeMode) {
                    view.resizeMode = targetResizeMode
                }
                view.subtitleView?.apply {
                    setStyle(
                        CaptionStyleCompat(
                            AndroidColor.WHITE,
                            AndroidColor.argb(subBgAlpha, 0, 0, 0),
                            AndroidColor.TRANSPARENT,
                            CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW,
                            AndroidColor.BLACK,
                            null,
                        ),
                    )
                    setFractionalTextSize(subTextSize)
                }
            },
            onRelease = { view ->
                view.player = null
            },
        )

        // 1b. Zero-reload in-memory WebVTT/SRT subtitle overlay (instant offset & rewind lookup)
        if (state.overlaySubtitleActive && state.selectedSubtitleId != null && state.error == null && !state.loading) {
            WatchSubtitleOverlay(
                exoPlayer = exoPlayer,
                overlayCuesFlow = viewModel.overlayCues,
                playbackTickFlow = viewModel.playbackTick,
                isPlaying = state.isPlaying,
                offsetMs = state.subtitleOffsetMs,
                fontSizePreset = state.subtitleFontSize,
                bgOpacity = subBgAlpha,
                controlsVisible = state.controlsVisible && !isInPictureInPictureMode,
                isInPip = isInPictureInPictureMode,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth(),
            )
        }

        // 2. Touch & Desktop Mouse Gesture Surface (disabled in PiP)
        // Mouse: single primary click toggles play/pause, double-click toggles fullscreen.
        // Touch: completely unchanged phone behaviour (tap HUD, double-tap ±10s/play, vertical drag brightness/volume).
        if (!isInPictureInPictureMode && state.error == null && !state.loading) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(state.isLocked) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                val first = event.changes.firstOrNull() ?: continue
                                if (first.type != PointerType.Mouse) continue

                                if (event.type == PointerEventType.Press && event.buttons.isPrimaryPressed) {
                                    first.consume()
                                    if (!isMouseActive) isMouseActive = true
                                    if (latestState.activeSheet != WatchPlayerSheet.NONE) {
                                        viewModel.closeSheet()
                                        continue
                                    }
                                    if (latestState.isLocked) {
                                        viewModel.toggleControlsVisible()
                                        bumpHud()
                                        continue
                                    }
                                    val now = android.os.SystemClock.uptimeMillis()
                                    if (now - lastMouseClickMs <= 260L) {
                                        pendingMouseClickJob?.cancel()
                                        pendingMouseClickJob = null
                                        lastMouseClickMs = 0L
                                        isImmersiveFullscreen = !isImmersiveFullscreen
                                        viewModel.setControlsVisible(true)
                                        bumpHud()
                                    } else {
                                        lastMouseClickMs = now
                                        pendingMouseClickJob?.cancel()
                                        pendingMouseClickJob = scope.launch {
                                            delay(260L)
                                            togglePlayPause()
                                            viewModel.setControlsVisible(true)
                                            pendingMouseClickJob = null
                                        }
                                    }
                                } else if (event.type == PointerEventType.Move && event.buttons.isPrimaryPressed) {
                                    // Prevent mouse drags on the video backdrop from firing touch vertical gestures
                                    first.consume()
                                }
                            }
                        }
                    }
                    .pointerInput(state.isLocked, containerSize) {
                        detectTapGestures(
                            onTap = {
                                if (state.activeSheet != WatchPlayerSheet.NONE) {
                                    viewModel.closeSheet()
                                } else {
                                    viewModel.toggleControlsVisible()
                                    bumpHud()
                                }
                            },
                            onDoubleTap = { offset ->
                                if (state.isLocked) return@detectTapGestures
                                val w = containerSize.width.toFloat().coerceAtLeast(1f)
                                when {
                                    offset.x < w * 0.35f -> seekByMs(-10_000L)
                                    offset.x > w * 0.65f -> seekByMs(10_000L)
                                    else -> {
                                        togglePlayPause()
                                    }
                                }
                            },
                        )
                    }
                    .pointerInput(state.isLocked, containerSize) {
                        var isLeftSide = true
                        var startBrightness = 0.5f
                        var startVolume = 0
                        var maxVolume = 15
                        var cumulativeDy = 0f

                        detectVerticalDragGestures(
                            onDragStart = { startOffset ->
                                if (state.isLocked) return@detectVerticalDragGestures
                                cumulativeDy = 0f
                                val halfW = containerSize.width / 2f
                                isLeftSide = startOffset.x < halfW
                                if (isLeftSide) {
                                    val lp = activityProvider()?.window?.attributes
                                    startBrightness = lp?.screenBrightness?.takeIf { it >= 0f } ?: 0.5f
                                } else {
                                    maxVolume = audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15
                                    startVolume = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 7
                                }
                            },
                            onVerticalDrag = { _, dragAmount ->
                                if (state.isLocked) return@detectVerticalDragGestures
                                cumulativeDy += dragAmount
                                val heightPx = (containerSize.height * 0.65f).coerceAtLeast(200f)
                                val deltaFraction = -cumulativeDy / heightPx
                                if (isLeftSide) {
                                    val next = WatchPlayerHelpers.computeDragBrightness(startBrightness, deltaFraction)
                                    val act = activityProvider()
                                    if (act != null) {
                                        val lp = act.window.attributes
                                        lp.screenBrightness = next
                                        act.window.attributes = lp
                                    }
                                    gestureOverlay = GestureOverlayState(
                                        kind = GestureOverlayKind.BRIGHTNESS,
                                        label = "${(next * 100f).roundToInt()}%",
                                        fraction = next,
                                    )
                                    gestureOverlayTick++
                                } else {
                                    val nextVol = WatchPlayerHelpers.computeDragVolume(startVolume, maxVolume, deltaFraction)
                                    audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, nextVol, 0)
                                    val frac = if (maxVolume > 0) nextVol.toFloat() / maxVolume.toFloat() else 0f
                                    gestureOverlay = GestureOverlayState(
                                        kind = GestureOverlayKind.VOLUME,
                                        label = "${(frac * 100f).roundToInt()}%",
                                        fraction = frac,
                                    )
                                    gestureOverlayTick++
                                }
                            },
                        )
                    }
                    .pointerInput(state.isLocked) {
                        // Two-finger pinch-to-zoom toggles Fill <-> Fit cleanly without conflicting with 1-finger gestures
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                            var cumulativeZoom = 1f
                            var handledPinch = false
                            do {
                                val event = awaitPointerEvent()
                                val pressedCount = event.changes.count { it.pressed }
                                if (pressedCount >= 2 && !latestState.isLocked && latestState.activeSheet == WatchPlayerSheet.NONE) {
                                    val zoomChange = event.calculateZoom()
                                    if (zoomChange != 1f && zoomChange.isFinite()) {
                                        cumulativeZoom *= zoomChange
                                        if (!handledPinch && cumulativeZoom >= 1.15f) {
                                            handledPinch = true
                                            viewModel.setAspectMode(PlayerAspectMode.FILL)
                                            gestureOverlay = GestureOverlayState(
                                                kind = GestureOverlayKind.ASPECT,
                                                label = "Fill",
                                            )
                                            gestureOverlayTick++
                                        } else if (!handledPinch && cumulativeZoom <= 0.85f) {
                                            handledPinch = true
                                            viewModel.setAspectMode(PlayerAspectMode.FIT)
                                            gestureOverlay = GestureOverlayState(
                                                kind = GestureOverlayKind.ASPECT,
                                                label = "Fit",
                                            )
                                            gestureOverlayTick++
                                        }
                                        event.changes.forEach { it.consume() }
                                    }
                                }
                            } while (event.changes.any { it.pressed })
                        }
                    },
            )
        }

        // 3. Loading / Error / Tailscale-Required states
        if (!isInPictureInPictureMode) {
            if (state.loading) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(
                        color = DarkPcColors.accent,
                        strokeWidth = 3.dp,
                        modifier = Modifier.size(40.dp),
                    )
                }
            } else if (!state.error.isNullOrBlank()) {
                PlayerErrorOverlay(
                    tailscaleRequired = state.tailscaleRequired,
                    message = state.error!!,
                    onRetry = viewModel::retry,
                    onBack = { exitPlayer(true) },
                )
            }
        }

        // 4. Gesture HUD indicator (Brightness / Volume / ±10s seek)
        var lastGestureOverlay by remember { mutableStateOf<GestureOverlayState?>(null) }
        if (gestureOverlay != null) {
            lastGestureOverlay = gestureOverlay
        }
        if (!isInPictureInPictureMode) {
            AnimatedVisibility(
                visible = gestureOverlay != null,
                enter = if (reducedMotion) {
                    EnterTransition.None
                } else {
                    fadeIn(tween(PcMotion.FadeFast, easing = PcMotion.EaseOut)) +
                        scaleIn(
                            initialScale = 0.92f,
                            animationSpec = tween(PcMotion.FadeFast, easing = PcMotion.EaseOut),
                        )
                },
                exit = if (reducedMotion) {
                    ExitTransition.None
                } else {
                    fadeOut(tween(PcMotion.FadeFast, easing = PcMotion.EaseIn)) +
                        scaleOut(
                            targetScale = 0.94f,
                            animationSpec = tween(PcMotion.FadeFast, easing = PcMotion.EaseIn),
                        )
                },
                modifier = Modifier.align(Alignment.Center),
            ) {
                (gestureOverlay ?: lastGestureOverlay)?.let { g ->
                    PlayerGesturePill(overlay = g)
                }
            }
        }

        // 5. Locked HUD (minimal Unlock button only)
        if (!isInPictureInPictureMode && state.isLocked && state.error == null) {
            AnimatedVisibility(
                visible = state.controlsVisible,
                enter = if (reducedMotion) {
                    EnterTransition.None
                } else {
                    fadeIn(tween(PcMotion.FadeStandard, easing = PcMotion.EaseOut)) +
                        slideInVertically(tween(PcMotion.FadeStandard, easing = PcMotion.EaseOut)) {
                            (it * 0.45f).roundToInt()
                        }
                },
                exit = if (reducedMotion) {
                    ExitTransition.None
                } else {
                    fadeOut(tween(PcMotion.FadeFast, easing = PcMotion.EaseIn)) +
                        slideOutVertically(tween(PcMotion.FadeFast, easing = PcMotion.EaseIn)) {
                            (it * 0.45f).roundToInt()
                        }
                },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .safeDrawingPadding()
                    .padding(bottom = 24.dp),
            ) {
                val unlockInteraction = remember { MutableInteractionSource() }
                Row(
                    modifier = Modifier
                        .pcPressScale(interactionSource = unlockInteraction, pressedScale = 0.95f)
                        .clip(RoundedCornerShape(999.dp))
                        .background(DarkPcColors.surface.copy(alpha = 0.92f))
                        .border(0.5.dp, DarkPcColors.hairline, RoundedCornerShape(999.dp))
                        .clickable(
                            interactionSource = unlockInteraction,
                            indication = ripple(),
                        ) {
                            viewModel.toggleLock()
                            bumpHud()
                        }
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.LockOpen,
                        contentDescription = "Unlock screen",
                        tint = DarkPcColors.accent,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = "Unlock controls",
                        color = DarkPcColors.text,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }

        // 6. Custom Netflix-style Compose HUD (hidden in PiP and when locked)
        if (!isInPictureInPictureMode && !state.isLocked && state.error == null && !state.loading) {
            AnimatedVisibility(
                visible = state.controlsVisible,
                enter = if (reducedMotion) {
                    EnterTransition.None
                } else {
                    fadeIn(tween(PcMotion.FadeStandard, easing = PcMotion.EaseOut))
                },
                exit = if (reducedMotion) {
                    ExitTransition.None
                } else {
                    fadeOut(tween(PcMotion.FadeFast, easing = PcMotion.EaseIn))
                },
                modifier = Modifier.fillMaxSize(),
            ) {
                val topSlideModifier = if (reducedMotion) {
                    Modifier
                } else {
                    Modifier.animateEnterExit(
                        enter = slideInVertically(tween(PcMotion.FadeStandard, easing = PcMotion.EaseOut)) {
                            -(it * 0.30f).roundToInt()
                        },
                        exit = slideOutVertically(tween(PcMotion.FadeFast, easing = PcMotion.EaseIn)) {
                            -(it * 0.30f).roundToInt()
                        },
                    )
                }
                val bottomSlideModifier = if (reducedMotion) {
                    Modifier
                } else {
                    Modifier.animateEnterExit(
                        enter = slideInVertically(tween(PcMotion.FadeStandard, easing = PcMotion.EaseOut)) {
                            (it * 0.30f).roundToInt()
                        },
                        exit = slideOutVertically(tween(PcMotion.FadeFast, easing = PcMotion.EaseIn)) {
                            (it * 0.30f).roundToInt()
                        },
                    )
                }
                Box(modifier = Modifier.fillMaxSize()) {
                    // Subtle top scrim for HUD legibility
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .height(104.dp)
                            .background(
                                Brush.verticalGradient(
                                    0.0f to Color.Black.copy(alpha = 0.82f),
                                    1.0f to Color.Transparent,
                                ),
                            ),
                    )
                    // Subtle bottom scrim for HUD legibility
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .height(148.dp)
                            .background(
                                Brush.verticalGradient(
                                    0.0f to Color.Transparent,
                                    1.0f to Color.Black.copy(alpha = 0.88f),
                                ),
                            ),
                    )

                    // Top bar
                    Row(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .then(topSlideModifier)
                            .fillMaxWidth()
                            .safeDrawingPadding()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        PlayerIconCircle(
                            icon = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back",
                            onClick = { exitPlayer(true) },
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = state.title.ifBlank { "Watch" },
                                    color = Color.White,
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                if (state.isOffline) {
                                    Row(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(DarkPcColors.accentSoft)
                                            .padding(horizontal = 8.dp, vertical = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.OfflinePin,
                                            contentDescription = null,
                                            tint = DarkPcColors.accent,
                                            modifier = Modifier.size(12.dp),
                                        )
                                        Text(
                                            text = "Offline",
                                            color = DarkPcColors.accent,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium,
                                        )
                                    }
                                }
                            }
                            if (!state.subtitle.isNullOrBlank()) {
                                Text(
                                    text = state.subtitle!!,
                                    color = DarkPcColors.onMediaDim,
                                    style = TabularNumStyle.copy(fontSize = 12.5.sp),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        if (state.jellyfinItemId.isNotBlank()) {
                            val spChip = syncPlayState.statusChip
                            if (spChip != null) {
                                SyncPlayStatusPill(
                                    chip = spChip,
                                    onClick = {
                                        viewModel.openSheet(WatchPlayerSheet.SYNCPLAY)
                                        bumpHud()
                                    },
                                )
                                if (roomChatManager != null && syncPlayState.joined) {
                                    PlayerRoomChatButton(
                                        unreadCount = roomChatState.unreadCount,
                                        connected = roomChatState.isConnected,
                                        onClick = {
                                            viewModel.openSheet(WatchPlayerSheet.ROOM_CHAT)
                                            bumpHud()
                                        },
                                    )
                                }
                            } else {
                                PlayerIconCircle(
                                    icon = Icons.Rounded.Group,
                                    contentDescription = "Watch together",
                                    busy = syncPlayState.busy,
                                    onClick = {
                                        viewModel.openSheet(WatchPlayerSheet.SYNCPLAY)
                                        bumpHud()
                                    },
                                )
                            }
                        }

                        val sleepShort = WatchPlayerHelpers.formatSleepTimerShort(
                            state.sleepTimerPreset,
                            state.sleepTimerRemainingSec,
                        )
                        if (sleepShort != null) {
                            PlayerTopPill(
                                icon = Icons.Rounded.Bedtime,
                                label = sleepShort,
                                onClick = {
                                    viewModel.openSheet(WatchPlayerSheet.SPEED)
                                    bumpHud()
                                },
                            )
                        }

                        if (!state.isOffline && state.qualityOptions.isNotEmpty()) {
                            PlayerTopPill(
                                icon = Icons.Rounded.HighQuality,
                                label = state.selectedQualityId.uppercase(),
                                onClick = {
                                    viewModel.openSheet(WatchPlayerSheet.QUALITY)
                                    bumpHud()
                                },
                            )
                        }

                        if (!state.isOffline && state.jellyfinItemId.isNotBlank()) {
                            PlayerIconCircle(
                                icon = Icons.Rounded.Cast,
                                contentDescription = "Cast to TV",
                                busy = state.castingToTv,
                                onClick = {
                                    smartCast.castWithSyncPlay(forcePicker = false) { picked, withSyncPlay ->
                                        viewModel.castToTv(
                                            sessionId = picked?.sessionId,
                                            deviceName = picked?.deviceName,
                                            startSyncPlay = withSyncPlay,
                                        )
                                    }
                                    bumpHud()
                                },
                            )
                        }

                        PlayerIconCircle(
                            icon = Icons.Rounded.PictureInPictureAlt,
                            contentDescription = "Picture-in-Picture",
                            onClick = enterPip,
                        )

                        PlayerIconCircle(
                            icon = if (isImmersiveFullscreen) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
                            contentDescription = if (isImmersiveFullscreen) "Exit fullscreen" else "Fullscreen",
                            onClick = {
                                isImmersiveFullscreen = !isImmersiveFullscreen
                                bumpHud()
                            },
                        )
                    }

                    // Center transport controls: -10s · Play/Pause · +10s
                    Row(
                        modifier = Modifier.align(Alignment.Center),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(38.dp),
                    ) {
                        PlayerIconCircle(
                            icon = Icons.Rounded.Replay10,
                            contentDescription = "Rewind 10 seconds",
                            sizeDp = 50,
                            iconSizeDp = 28,
                            onClick = { seekByMs(-10_000L) },
                        )
                        val centerPlayInteraction = remember { MutableInteractionSource() }
                        Box(
                            modifier = Modifier
                                .size(66.dp)
                                .pcPressScale(interactionSource = centerPlayInteraction, pressedScale = 0.92f)
                                .clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.56f))
                                .border(1.dp, Color.White.copy(alpha = 0.24f), CircleShape)
                                .pcHoverHighlight()
                                .clickable(
                                    interactionSource = centerPlayInteraction,
                                    indication = ripple(),
                                ) {
                                    togglePlayPause()
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            AnimatedContent(
                                targetState = state.isBuffering to state.isPlaying,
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
                                label = "playerCenterPlayPause",
                            ) { (buffering, playing) ->
                                if (buffering) {
                                    CircularProgressIndicator(
                                        color = DarkPcColors.accent,
                                        strokeWidth = 3.dp,
                                        modifier = Modifier.size(30.dp),
                                    )
                                } else {
                                    Icon(
                                        imageVector = if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                        contentDescription = if (playing) "Pause" else "Play",
                                        tint = Color.White,
                                        modifier = Modifier.size(38.dp),
                                    )
                                }
                            }
                        }
                        PlayerIconCircle(
                            icon = Icons.Rounded.Forward10,
                            contentDescription = "Forward 10 seconds",
                            sizeDp = 50,
                            iconSizeDp = 28,
                            onClick = { seekByMs(10_000L) },
                        )
                    }

                    // Bottom bar: floating scrub preview + scrubber + timestamps + utility actions
                    val playbackTick by viewModel.playbackTick.collectAsStateWithLifecycle()
                    val effectiveDuration = state.durationMs.takeIf { it > 0L } ?: state.runtimeMs
                    val displayPosition = if (isScrubbing) scrubPositionMs else playbackTick.positionMs
                    val remainingMs = (effectiveDuration - displayPosition).coerceAtLeast(0L)
                    var safeBottomOriginX by remember { mutableFloatStateOf(0f) }
                    var safeBottomWidthPx by remember { mutableFloatStateOf(0f) }
                    var scrubberLeftInSafePx by remember { mutableFloatStateOf(0f) }
                    var scrubberWidthPx by remember { mutableFloatStateOf(1f) }
                    var bottomBarHeightPx by remember { mutableIntStateOf(0) }

                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .then(bottomSlideModifier)
                            .fillMaxWidth()
                            .safeDrawingPadding()
                            .onGloballyPositioned { coords ->
                                safeBottomOriginX = coords.positionInRoot().x
                                safeBottomWidthPx = coords.size.width.toFloat()
                            },
                    ) {
                        Column(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .onSizeChanged { bottomBarHeightPx = it.height }
                                .padding(horizontal = 20.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Text(
                                    text = WatchPlayerHelpers.formatTimeMs(displayPosition),
                                    color = Color.White,
                                    style = TabularNumStyle.copy(
                                        fontSize = 12.5.sp,
                                        fontWeight = FontWeight.Medium,
                                    ),
                                )
                                WatchScrubberBar(
                                    positionMs = displayPosition,
                                    bufferedMs = playbackTick.bufferedMs,
                                    durationMs = effectiveDuration,
                                    chapters = state.chapters,
                                    hoverPositionMs = hoverScrubPositionMs,
                                    onHoverPositionChange = { posMs ->
                                        hoverScrubPositionMs = posMs
                                        if (posMs != null) bumpHud()
                                    },
                                    onScrubStart = { posMs ->
                                        isScrubbing = true
                                        scrubPositionMs = posMs
                                        bumpHud()
                                    },
                                    onScrubMove = { posMs ->
                                        scrubPositionMs = posMs
                                    },
                                    onScrubEnd = { posMs ->
                                        isScrubbing = false
                                        val safe = posMs.coerceAtLeast(0L)
                                        if (latestSyncPlayState.joined) {
                                            viewModel.requestSyncPlaySeek(safe)
                                        } else {
                                            exoPlayer.seekTo(safe)
                                            viewModel.onUserSeek(safe)
                                        }
                                        bumpHud()
                                    },
                                    modifier = Modifier
                                        .weight(1f)
                                        .onGloballyPositioned { coords ->
                                            scrubberLeftInSafePx = coords.positionInRoot().x - safeBottomOriginX
                                            scrubberWidthPx = coords.size.width.toFloat().coerceAtLeast(1f)
                                        },
                                )
                                Text(
                                    text = "-${WatchPlayerHelpers.formatTimeMs(remainingMs)}",
                                    color = DarkPcColors.onMediaDim,
                                    style = TabularNumStyle.copy(
                                        fontSize = 12.5.sp,
                                        fontWeight = FontWeight.Medium,
                                    ),
                                )
                            }

                            if (windowInfo.isDesktopLayout) {
                                // Native desktop transport bar: Left (transport + inline volume + time) | Right (utilities + fullscreen)
                                var desktopVolFrac by remember(audioManager, gestureOverlayTick) {
                                    val maxV = audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15
                                    val curV = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 7
                                    val muted = audioManager?.isStreamMute(AudioManager.STREAM_MUSIC) == true || curV == 0
                                    mutableFloatStateOf(if (muted || maxV <= 0) 0f else curV.toFloat() / maxV.toFloat())
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        DesktopTransportIconButton(
                                            icon = if (state.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                            contentDescription = if (state.isPlaying) "Pause" else "Play",
                                            highlighted = true,
                                            onClick = {
                                                togglePlayPause()
                                                bumpHud()
                                            },
                                        )
                                        DesktopTransportIconButton(
                                            icon = Icons.Rounded.Replay10,
                                            contentDescription = "Rewind 10 seconds",
                                            onClick = { seekByMs(-10_000L) },
                                        )
                                        DesktopTransportIconButton(
                                            icon = Icons.Rounded.Forward10,
                                            contentDescription = "Forward 10 seconds",
                                            onClick = { seekByMs(10_000L) },
                                        )
                                        if (state.nextEpisode != null) {
                                            DesktopTransportIconButton(
                                                icon = Icons.Rounded.SkipNext,
                                                contentDescription = "Next episode",
                                                onClick = {
                                                    viewModel.playNextEpisodeNow()
                                                    bumpHud()
                                                },
                                            )
                                        }

                                        Spacer(modifier = Modifier.width(6.dp))

                                        // Mute toggle + inline desktop volume slider
                                        DesktopTransportIconButton(
                                            icon = if (desktopVolFrac <= 0.01f) {
                                                Icons.AutoMirrored.Rounded.VolumeOff
                                            } else {
                                                Icons.AutoMirrored.Rounded.VolumeUp
                                            },
                                            contentDescription = if (desktopVolFrac <= 0.01f) "Unmute" else "Mute",
                                            onClick = {
                                                audioManager?.adjustStreamVolume(
                                                    AudioManager.STREAM_MUSIC,
                                                    AudioManager.ADJUST_TOGGLE_MUTE,
                                                    0,
                                                )
                                                val maxV = audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15
                                                val curV = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
                                                val muted = audioManager?.isStreamMute(AudioManager.STREAM_MUSIC) == true || curV == 0
                                                desktopVolFrac = if (muted || maxV <= 0) 0f else curV.toFloat() / maxV.toFloat()
                                                bumpHud()
                                            },
                                        )
                                        DesktopVolumeSlider(
                                            fraction = desktopVolFrac,
                                            onFractionChange = { frac ->
                                                desktopVolFrac = frac
                                                val maxV = audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15
                                                val nextV = (frac * maxV).roundToInt().coerceIn(0, maxV)
                                                audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, nextV, 0)
                                                bumpHud()
                                            },
                                        )

                                        Spacer(modifier = Modifier.width(10.dp))

                                        Text(
                                            text = "${WatchPlayerHelpers.formatTimeMs(displayPosition)} / ${WatchPlayerHelpers.formatTimeMs(effectiveDuration)}",
                                            color = DarkPcColors.onMediaDim,
                                            style = TabularNumStyle.copy(
                                                fontSize = 12.5.sp,
                                                fontWeight = FontWeight.Medium,
                                            ),
                                            maxLines = 1,
                                        )
                                    }

                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        PlayerBottomAction(
                                            icon = Icons.Rounded.Subtitles,
                                            label = "Subtitles",
                                            highlighted = state.selectedSubtitleId != null,
                                            onClick = {
                                                viewModel.openSheet(WatchPlayerSheet.TRACKS)
                                                bumpHud()
                                            },
                                        )
                                        if (state.chapters.isNotEmpty()) {
                                            PlayerBottomAction(
                                                icon = Icons.AutoMirrored.Rounded.FormatListBulleted,
                                                label = "Chapters",
                                                onClick = {
                                                    viewModel.openSheet(WatchPlayerSheet.CHAPTERS)
                                                    bumpHud()
                                                },
                                            )
                                        }
                                        val hasActiveControl = state.playbackSpeed != 1.0f ||
                                            state.aspectMode != PlayerAspectMode.FIT ||
                                            state.audioBoostDb > 0 ||
                                            state.sleepTimerPreset != SleepTimerPreset.OFF
                                        val controlsLabel = when {
                                            state.playbackSpeed != 1.0f -> WatchPlayerHelpers.formatSpeed(state.playbackSpeed)
                                            state.audioBoostDb > 0 -> "+${state.audioBoostDb}dB"
                                            else -> "Controls"
                                        }
                                        PlayerBottomAction(
                                            icon = Icons.Rounded.Tune,
                                            label = controlsLabel,
                                            highlighted = hasActiveControl,
                                            onClick = {
                                                viewModel.openSheet(WatchPlayerSheet.SPEED)
                                                bumpHud()
                                            },
                                        )
                                        PlayerBottomAction(
                                            icon = Icons.Rounded.AspectRatio,
                                            label = state.aspectMode.label,
                                            highlighted = state.aspectMode != PlayerAspectMode.FIT,
                                            onClick = {
                                                val next = viewModel.cycleAspectMode()
                                                gestureOverlay = GestureOverlayState(
                                                    kind = GestureOverlayKind.ASPECT,
                                                    label = next.label,
                                                )
                                                gestureOverlayTick++
                                                bumpHud()
                                            },
                                        )
                                        DesktopTransportIconButton(
                                            icon = if (isImmersiveFullscreen) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
                                            contentDescription = if (isImmersiveFullscreen) "Exit fullscreen" else "Fullscreen",
                                            onClick = {
                                                isImmersiveFullscreen = !isImmersiveFullscreen
                                                bumpHud()
                                            },
                                        )
                                        DesktopTransportIconButton(
                                            icon = Icons.Rounded.Lock,
                                            contentDescription = "Lock controls",
                                            onClick = {
                                                viewModel.toggleLock()
                                                bumpHud()
                                            },
                                        )
                                    }
                                }
                            } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceEvenly,
                            ) {
                                PlayerBottomAction(
                                    icon = Icons.Rounded.Subtitles,
                                    label = "Audio & Subtitles",
                                    highlighted = state.selectedSubtitleId != null,
                                    onClick = {
                                        viewModel.openSheet(WatchPlayerSheet.TRACKS)
                                        bumpHud()
                                    },
                                )
                                if (state.chapters.isNotEmpty()) {
                                    PlayerBottomAction(
                                        icon = Icons.AutoMirrored.Rounded.FormatListBulleted,
                                        label = "Chapters",
                                        onClick = {
                                            viewModel.openSheet(WatchPlayerSheet.CHAPTERS)
                                            bumpHud()
                                        },
                                    )
                                }
                                val hasActiveControl = state.playbackSpeed != 1.0f ||
                                    state.aspectMode != PlayerAspectMode.FIT ||
                                    state.audioBoostDb > 0 ||
                                    state.sleepTimerPreset != SleepTimerPreset.OFF
                                val controlsLabel = when {
                                    state.playbackSpeed != 1.0f -> "Controls (${WatchPlayerHelpers.formatSpeed(state.playbackSpeed)})"
                                    state.audioBoostDb > 0 -> "Controls (+${state.audioBoostDb}dB)"
                                    state.aspectMode != PlayerAspectMode.FIT -> "Controls (${state.aspectMode.label})"
                                    else -> "Controls"
                                }
                                PlayerBottomAction(
                                    icon = Icons.Rounded.Tune,
                                    label = controlsLabel,
                                    highlighted = hasActiveControl,
                                    onClick = {
                                        viewModel.openSheet(WatchPlayerSheet.SPEED)
                                        bumpHud()
                                    },
                                )
                                PlayerBottomAction(
                                    icon = Icons.Rounded.AspectRatio,
                                    label = state.aspectMode.label,
                                    highlighted = state.aspectMode != PlayerAspectMode.FIT,
                                    onClick = {
                                        val next = viewModel.cycleAspectMode()
                                        gestureOverlay = GestureOverlayState(
                                            kind = GestureOverlayKind.ASPECT,
                                            label = next.label,
                                        )
                                        gestureOverlayTick++
                                        bumpHud()
                                    },
                                )
                                PlayerBottomAction(
                                    icon = Icons.Rounded.Lock,
                                    label = "Lock",
                                    onClick = {
                                        viewModel.toggleLock()
                                        bumpHud()
                                    },
                                )
                                if (state.nextEpisode != null) {
                                    PlayerBottomAction(
                                        icon = Icons.Rounded.SkipNext,
                                        label = "Next Episode",
                                        onClick = {
                                            viewModel.playNextEpisodeNow()
                                            bumpHud()
                                        },
                                    )
                                }
                            }
                            }
                        }

                        val previewPosMs = when {
                            isScrubbing -> scrubPositionMs
                            hoverScrubPositionMs != null -> hoverScrubPositionMs
                            else -> null
                        }
                        if (previewPosMs != null && effectiveDuration > 0L) {
                            WatchScrubPreviewPopup(
                                positionMs = previewPosMs,
                                durationMs = effectiveDuration,
                                trickplay = state.trickplay,
                                chapters = state.chapters,
                                tileCache = trickplayCache,
                                scrubberLeftPx = scrubberLeftInSafePx,
                                scrubberWidthPx = scrubberWidthPx,
                                containerWidthPx = safeBottomWidthPx,
                                bottomClearancePx = bottomBarHeightPx,
                                modifier = Modifier.align(Alignment.BottomStart),
                            )
                        }
                    }
                }
            }
        }

        // 7. Buffering spinner when HUD is hidden
        if (!isInPictureInPictureMode && state.isBuffering && !state.controlsVisible && !state.loading && state.error == null) {
            CircularProgressIndicator(
                color = DarkPcColors.accent,
                strokeWidth = 3.dp,
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(36.dp),
            )
        }

        // 7a. Always-visible compact SyncPlay status chip (+ unread chat pill) when HUD is hidden
        if (!isInPictureInPictureMode &&
            !state.controlsVisible &&
            !state.loading &&
            state.error == null &&
            state.activeSheet == WatchPlayerSheet.NONE
        ) {
            syncPlayState.statusChip?.let { chip ->
                Row(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .safeDrawingPadding()
                        .padding(top = 12.dp, end = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (roomChatManager != null && syncPlayState.joined && roomChatState.unreadCount > 0) {
                        PlayerRoomChatButton(
                            unreadCount = roomChatState.unreadCount,
                            connected = roomChatState.isConnected,
                            onClick = {
                                viewModel.openSheet(WatchPlayerSheet.ROOM_CHAT)
                                bumpHud()
                            },
                        )
                    }
                    SyncPlayStatusPill(
                        chip = chip,
                        onClick = {
                            viewModel.openSheet(WatchPlayerSheet.SYNCPLAY)
                            bumpHud()
                        },
                    )
                }
            }
        }

        // 7b. Netflix-style Skip Intro / Skip Credits / Skip Recap floating pill (visible even when HUD is hidden)
        val activeSeg = state.activeSegment
        var lastRenderedSegment by remember(state.jellyfinItemId) { mutableStateOf<WatchMediaSegment?>(null) }
        if (activeSeg != null) {
            lastRenderedSegment = activeSeg
        }
        val showSkipPill = !isInPictureInPictureMode &&
            !state.isLocked &&
            !state.loading &&
            state.error == null &&
            state.activeSheet == WatchPlayerSheet.NONE &&
            !state.showNextEpisodeCard &&
            !isScrubbing &&
            activeSeg != null &&
            activeSeg.key !in state.dismissedSegmentKeys
        val skipBottomPad by animateDpAsState(
            targetValue = if (state.controlsVisible) 104.dp else 28.dp,
            animationSpec = PcMotion.fadeSpec(PcMotion.FadeStandard, reducedMotion),
            label = "skip_pill_bottom_pad",
        )
        AnimatedVisibility(
            visible = showSkipPill,
            enter = if (reducedMotion) {
                EnterTransition.None
            } else {
                fadeIn(tween(PcMotion.FadeStandard, easing = PcMotion.EaseOut)) +
                    slideInHorizontally(tween(PcMotion.FadeStandard, easing = PcMotion.EaseOut)) {
                        (it * 0.45f).roundToInt()
                    }
            },
            exit = if (reducedMotion) {
                ExitTransition.None
            } else {
                fadeOut(tween(PcMotion.FadeFast, easing = PcMotion.EaseIn)) +
                    slideOutHorizontally(tween(PcMotion.FadeFast, easing = PcMotion.EaseIn)) {
                        (it * 0.45f).roundToInt()
                    }
            },
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .safeDrawingPadding()
                .padding(end = 20.dp, bottom = skipBottomPad),
        ) {
            val seg = activeSeg ?: lastRenderedSegment
            if (seg != null) {
                SkipSegmentPill(
                    label = WatchPlayerHelpers.segmentButtonLabel(seg.type),
                    onSkip = {
                        val dur = state.durationMs.takeIf { it > 0L } ?: state.runtimeMs
                        val target = if (dur > 0L) seg.endMs.coerceIn(0L, dur) else seg.endMs.coerceAtLeast(0L)
                        if (latestSyncPlayState.joined) {
                            viewModel.requestSyncPlaySeek(target)
                        } else {
                            exoPlayer.seekTo(target)
                            viewModel.onUserSeek(target)
                        }
                    },
                    onDismiss = {
                        viewModel.dismissSegment(seg.key)
                    },
                )
            }
        }

        // 8. Next Episode auto-play overlay (final 15s, Outro segment, or ended)
        var lastNextEpisode by remember(state.jellyfinItemId) { mutableStateOf<WatchNextEpisode?>(null) }
        if (state.nextEpisode != null) {
            lastNextEpisode = state.nextEpisode
        }
        val showNextEp = !isInPictureInPictureMode &&
            state.showNextEpisodeCard &&
            state.activeSheet == WatchPlayerSheet.NONE &&
            state.nextEpisode != null
        val nextEpBottomPad by animateDpAsState(
            targetValue = if (state.controlsVisible) 100.dp else 24.dp,
            animationSpec = PcMotion.fadeSpec(PcMotion.FadeStandard, reducedMotion),
            label = "next_ep_bottom_pad",
        )
        AnimatedVisibility(
            visible = showNextEp,
            enter = if (reducedMotion) {
                EnterTransition.None
            } else {
                fadeIn(tween(PcMotion.FadeStandard, easing = PcMotion.EaseOut)) +
                    slideInHorizontally(tween(PcMotion.FadeStandard, easing = PcMotion.EaseOut)) {
                        (it * 0.35f).roundToInt()
                    }
            },
            exit = if (reducedMotion) {
                ExitTransition.None
            } else {
                fadeOut(tween(PcMotion.FadeFast, easing = PcMotion.EaseIn)) +
                    slideOutHorizontally(tween(PcMotion.FadeFast, easing = PcMotion.EaseIn)) {
                        (it * 0.35f).roundToInt()
                    }
            },
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .safeDrawingPadding()
                .padding(end = 20.dp, bottom = nextEpBottomPad),
        ) {
            (state.nextEpisode ?: lastNextEpisode)?.let { nextEp ->
                NextEpisodeOverlayCard(
                    nextEpisode = nextEp,
                    countdownSec = state.nextEpisodeCountdownSec,
                    onPlayNow = viewModel::playNextEpisodeNow,
                    onCancel = viewModel::dismissNextEpisode,
                )
            }
        }

        // 9. Transient Toast message (e.g. HLS fallback or Cast error)
        var lastToastMessage by remember { mutableStateOf<String?>(null) }
        if (!state.toastMessage.isNullOrBlank()) {
            lastToastMessage = state.toastMessage
        }
        AnimatedVisibility(
            visible = !isInPictureInPictureMode && !state.toastMessage.isNullOrBlank(),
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
                .safeDrawingPadding()
                .padding(top = 64.dp),
        ) {
            (state.toastMessage ?: lastToastMessage)?.let { msg ->
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(DarkPcColors.surface.copy(alpha = 0.94f))
                        .border(0.5.dp, DarkPcColors.hairline, RoundedCornerShape(999.dp))
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = msg,
                        color = DarkPcColors.text,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }

        // 9b. Transient Room Chat / quick reaction preview pill when chat sheet is closed
        var lastRoomChatPreview by remember { mutableStateOf<RoomChatPreview?>(null) }
        val activeRoomChatPreview = roomChatState.transientPreview
        if (activeRoomChatPreview != null) {
            lastRoomChatPreview = activeRoomChatPreview
        }
        AnimatedVisibility(
            visible = !isInPictureInPictureMode &&
                roomChatManager != null &&
                syncPlayState.joined &&
                state.activeSheet != WatchPlayerSheet.ROOM_CHAT &&
                state.toastMessage.isNullOrBlank() &&
                activeRoomChatPreview != null,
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
                .safeDrawingPadding()
                .padding(top = 64.dp, start = 16.dp, end = 16.dp),
        ) {
            (activeRoomChatPreview ?: lastRoomChatPreview)?.let { preview ->
                RoomChatPreviewPill(
                    preview = preview,
                    colors = DarkPcColors,
                    onClick = {
                        viewModel.openSheet(WatchPlayerSheet.ROOM_CHAT)
                        bumpHud()
                    },
                )
            }
        }

        // 10. Landscape-friendly Bottom/Overlay Sheets (Quality / Audio & Subtitles / Chapters / Controls / SyncPlay / Room Chat)
        var lastActiveSheet by remember { mutableStateOf(WatchPlayerSheet.NONE) }
        if (state.activeSheet != WatchPlayerSheet.NONE) {
            lastActiveSheet = state.activeSheet
        }
        AnimatedVisibility(
            visible = !isInPictureInPictureMode && state.activeSheet != WatchPlayerSheet.NONE,
            enter = if (reducedMotion) {
                EnterTransition.None
            } else {
                fadeIn(tween(PcMotion.FadeStandard, easing = PcMotion.EaseOut))
            },
            exit = if (reducedMotion) {
                ExitTransition.None
            } else {
                fadeOut(tween(PcMotion.FadeFast, easing = PcMotion.EaseIn))
            },
            modifier = Modifier.fillMaxSize(),
        ) {
            val renderedSheet = if (state.activeSheet != WatchPlayerSheet.NONE) state.activeSheet else lastActiveSheet
            if (renderedSheet != WatchPlayerSheet.NONE) {
                PlayerSelectionOverlay(
                    sheet = renderedSheet,
                    state = state,
                    playbackTickFlow = viewModel.playbackTick,
                    syncPlayState = syncPlayState,
                    roomChatState = roomChatState,
                    roomChatAvailable = roomChatManager != null,
                    onOpenRoomChat = {
                        viewModel.openSheet(WatchPlayerSheet.ROOM_CHAT)
                        bumpHud()
                    },
                    onSendRoomChatMessage = { text -> roomChatManager?.sendMessage(text) ?: false },
                    onSendRoomChatReaction = { reaction -> roomChatManager?.sendReaction(reaction) ?: false },
                    onSelectQuality = viewModel::selectQuality,
                    onSelectMediaSource = viewModel::selectMediaSource,
                    onSelectAudio = viewModel::selectAudioTrack,
                    onSelectSubtitle = viewModel::selectSubtitleTrack,
                    onAdjustSubtitleOffset = viewModel::adjustSubtitleOffset,
                    onNudgeSubtitleOffsetMs = viewModel::nudgeSubtitleOffsetMs,
                    onResetSubtitleOffset = viewModel::resetSubtitleOffset,
                    onOpenSubtitleSync = viewModel::openSubtitleSync,
                    onCloseSubtitleSync = viewModel::closeSubtitleSync,
                    onRefreshSubtitleCues = viewModel::refreshSubtitleCues,
                    onApplyHeardItNowCue = viewModel::applyHeardItNowCue,
                    onAutoSyncSubtitle = viewModel::autoSyncCurrentSubtitle,
                    onSaveSubtitleOffset = viewModel::saveSubtitleOffsetToFile,
                    onRestoreSubtitleBackup = viewModel::restoreSubtitleBackup,
                    onSelectSubtitleFontSize = viewModel::setSubtitleFontSize,
                    onSelectSubtitleBgOpacity = viewModel::setSubtitleBgOpacity,
                    onSelectChapter = { startMs ->
                        val dur = state.durationMs.takeIf { it > 0L } ?: state.runtimeMs
                        val target = if (dur > 0L) startMs.coerceIn(0L, dur) else startMs.coerceAtLeast(0L)
                        if (latestSyncPlayState.joined) {
                            viewModel.requestSyncPlaySeek(target)
                        } else {
                            exoPlayer.seekTo(target)
                            viewModel.onUserSeek(target)
                        }
                        viewModel.closeSheet()
                        bumpHud()
                    },
                    onOpenSubtitleSearch = viewModel::openSubtitleSearch,
                    onCloseSubtitleSearch = viewModel::closeSubtitleSearch,
                    onDownloadRemoteSubtitle = viewModel::downloadRemoteSubtitle,
                    onSelectSpeed = viewModel::selectPlaybackSpeed,
                    onSelectAspectMode = viewModel::setAspectMode,
                    onSelectAudioBoostDb = viewModel::setAudioBoostDb,
                    onSelectSleepTimer = viewModel::setSleepTimer,
                    onRefreshSyncPlayGroups = viewModel::refreshSyncPlayGroups,
                    onCreateSyncPlayGroup = viewModel::createSyncPlayGroup,
                    onJoinSyncPlayGroup = viewModel::joinSyncPlayGroup,
                    onQueueCurrentItemInSyncPlay = viewModel::queueCurrentItemInSyncPlay,
                    onLeaveSyncPlayGroup = { viewModel.leaveSyncPlayGroup(showToast = true) },
                    onDismiss = viewModel::closeSheet,
                )
            }
        }
    }
}

@OptIn(UnstableApi::class)
private fun extractEmbeddedTextTracks(
    tracks: Tracks,
    attachedSidecarIds: Set<String>,
): List<ExoEmbeddedTextTrack> {
    val textGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
    val embeddedGroups = textGroups.filter { group ->
        (0 until group.length).none { idx ->
            val fid = group.getTrackFormat(idx).id
            attachedSidecarIds.any { extId -> WatchPlayerHelpers.matchesAttachedSubtitleId(fid, extId) }
        }
    }
    val result = mutableListOf<ExoEmbeddedTextTrack>()
    embeddedGroups.forEachIndexed { embeddedGroupIdx, group ->
        for (trackIdx in 0 until group.length) {
            if (!group.isTrackSupported(trackIdx)) continue
            val fmt = group.getTrackFormat(trackIdx)
            result.add(
                ExoEmbeddedTextTrack(
                    groupIndex = embeddedGroupIdx,
                    trackIndex = trackIdx,
                    formatId = fmt.id,
                    label = fmt.label,
                    language = fmt.language,
                    mimeType = fmt.sampleMimeType,
                    isDefault = (fmt.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0,
                    isForced = (fmt.selectionFlags and C.SELECTION_FLAG_FORCED) != 0,
                ),
            )
        }
    }
    return result
}

@OptIn(UnstableApi::class)
private fun applySubtitleSelection(
    player: ExoPlayer,
    selectedSubtitleId: String?,
    subtitleTracks: List<PlayerSubtitleEntry>,
    attachedSidecarIds: Set<String>,
) {
    val currentParams = player.trackSelectionParameters
    val builder = currentParams.buildUpon()
    if (selectedSubtitleId == null) {
        builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
        builder.clearOverridesOfType(C.TRACK_TYPE_TEXT)
        val nextParams = builder.build()
        if (nextParams != currentParams) {
            player.trackSelectionParameters = nextParams
        }
        return
    }
    builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
    builder.clearOverridesOfType(C.TRACK_TYPE_TEXT)

    val selectedEntry = subtitleTracks.firstOrNull { it.id == selectedSubtitleId }
    val textGroups = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
    val effectiveSidecarIds = attachedSidecarIds.ifEmpty {
        subtitleTracks
            .filter { it.isExternal || WatchPlayerHelpers.isLocalFileUri(it.uri) }
            .map { it.id }
            .toSet()
    }
    val (sidecarGroups, embeddedGroups) = textGroups.partition { group ->
        (0 until group.length).any { idx ->
            val fid = group.getTrackFormat(idx).id
            effectiveSidecarIds.any { extId -> WatchPlayerHelpers.matchesAttachedSubtitleId(fid, extId) }
        }
    }
    var matched = false

    // 1. Direct match for ExoPlayer-discovered embedded text tracks (offline playback)
    val targetEmbeddedGroupIdx = selectedEntry?.exoEmbeddedGroupIndex
    if (targetEmbeddedGroupIdx != null) {
        val tIdx = selectedEntry.exoTrackIndex
        if (targetEmbeddedGroupIdx in embeddedGroups.indices) {
            val grp = embeddedGroups[targetEmbeddedGroupIdx]
            if (tIdx in 0 until grp.length && grp.isTrackSupported(tIdx)) {
                builder.setOverrideForType(TrackSelectionOverride(grp.mediaTrackGroup, tIdx))
                matched = true
            }
        }
        val targetFmtId = selectedEntry.exoFormatId
        if (!matched && !targetFmtId.isNullOrBlank()) {
            for (group in embeddedGroups) {
                for (i in 0 until group.length) {
                    if (!group.isTrackSupported(i)) continue
                    if (group.getTrackFormat(i).id == targetFmtId) {
                        builder.setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                        matched = true
                        break
                    }
                }
                if (matched) break
            }
        }
    }

    // 2. Direct ID match against attached external / sidecar / on-demand HTTP subtitle tracks
    if (!matched) {
        for (group in textGroups) {
            for (i in 0 until group.length) {
                val fmt = group.getTrackFormat(i)
                if (WatchPlayerHelpers.matchesAttachedSubtitleId(fmt.id, selectedSubtitleId)) {
                    builder.setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                    matched = true
                    break
                }
            }
            if (matched) break
        }
    }

    // 3. Exact label match (scoped to sidecar groups for external entries, embedded groups otherwise)
    if (!matched && selectedEntry != null) {
        val candidateGroups = if (selectedEntry.isExternal) sidecarGroups.ifEmpty { textGroups } else embeddedGroups
        for (group in candidateGroups) {
            for (i in 0 until group.length) {
                val fmt = group.getTrackFormat(i)
                if (!fmt.label.isNullOrBlank() && fmt.label.equals(selectedEntry.label, ignoreCase = true)) {
                    builder.setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                    matched = true
                    break
                }
            }
            if (matched) break
        }
    }

    // 4. Native embedded MKV/MP4 text tracks demuxed by ExoPlayer (Direct Play / fallback)
    if (!matched && selectedEntry != null && !selectedEntry.isExternal) {
        val embeddedEntries = subtitleTracks.filter {
            !it.isExternal && !WatchPlayerHelpers.isLocalFileUri(it.uri)
        }
        val embeddedPos = embeddedEntries.indexOfFirst { it.id == selectedSubtitleId }

        // 4a. Container index match when track count aligns or language is compatible
        if (embeddedPos in embeddedGroups.indices) {
            val grp = embeddedGroups[embeddedPos]
            val fmt = if (grp.length > 0) grp.getTrackFormat(0) else null
            val langCompatible = fmt == null ||
                fmt.language.isNullOrBlank() ||
                fmt.language.equals("und", ignoreCase = true) ||
                selectedEntry.language.isBlank() ||
                WatchPlayerHelpers.languagesMatch(fmt.language, selectedEntry.language)
            if (langCompatible || embeddedGroups.size == embeddedEntries.size) {
                builder.setOverrideForType(TrackSelectionOverride(grp.mediaTrackGroup, 0))
                matched = true
            }
        }

        // 4b. Language + forced flag match across native embedded groups
        if (!matched && selectedEntry.language.isNotBlank()) {
            var fallbackLangCandidate: Pair<Tracks.Group, Int>? = null
            for (group in embeddedGroups) {
                for (i in 0 until group.length) {
                    val fmt = group.getTrackFormat(i)
                    if (WatchPlayerHelpers.languagesMatch(fmt.language, selectedEntry.language)) {
                        val isForced = (fmt.selectionFlags and C.SELECTION_FLAG_FORCED) != 0
                        if (isForced == selectedEntry.isForced) {
                            builder.setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                            matched = true
                            break
                        } else if (fallbackLangCandidate == null) {
                            fallbackLangCandidate = group to i
                        }
                    }
                }
                if (matched) break
            }
            if (!matched && fallbackLangCandidate != null) {
                builder.setOverrideForType(
                    TrackSelectionOverride(fallbackLangCandidate.first.mediaTrackGroup, fallbackLangCandidate.second),
                )
                matched = true
            }
        }

        // 4c. Final fallback to container order if available
        if (!matched && embeddedPos in embeddedGroups.indices) {
            builder.setOverrideForType(TrackSelectionOverride(embeddedGroups[embeddedPos].mediaTrackGroup, 0))
            matched = true
        }
    }

    if (!matched && selectedEntry != null && selectedEntry.language.isNotBlank()) {
        builder.setPreferredTextLanguage(selectedEntry.language)
    }
    val nextParams = builder.build()
    if (nextParams != currentParams) {
        player.trackSelectionParameters = nextParams
    }
}

@OptIn(UnstableApi::class)
private fun applyDirectAudioSelection(
    player: ExoPlayer,
    selectedAudioIndex: Int,
    audioTracks: List<PlayerAudioEntry>,
) {
    val audioGroups = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
    if (audioGroups.isEmpty()) return
    val targetEntry = audioTracks.firstOrNull { it.index == selectedAudioIndex }
    val posInList = audioTracks.indexOfFirst { it.index == selectedAudioIndex }
    val builder = player.trackSelectionParameters.buildUpon()
    var matched = false

    // Match by order when track count aligns — ONLY if the track is actually supported by MediaCodec
    // (never force TrackSelectionOverride onto an unsupported TrueHD/DTS track).
    if (posInList in audioGroups.indices && audioGroups[posInList].isTrackSupported(0)) {
        builder.setOverrideForType(TrackSelectionOverride(audioGroups[posInList].mediaTrackGroup, 0))
        matched = true
    } else if (targetEntry != null && targetEntry.language.isNotBlank()) {
        for (group in audioGroups) {
            for (i in 0 until group.length) {
                if (!group.isTrackSupported(i)) continue
                val fmt = group.getTrackFormat(i)
                if (WatchPlayerHelpers.languagesMatch(fmt.language, targetEntry.language)) {
                    builder.setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                    matched = true
                    break
                }
            }
            if (matched) break
        }
    }
    if (matched) {
        player.trackSelectionParameters = builder.build()
    }
}

@Composable
private fun WatchScrubberBar(
    positionMs: Long,
    bufferedMs: Long,
    durationMs: Long,
    chapters: List<WatchChapter>,
    onScrubStart: (Long) -> Unit,
    onScrubMove: (Long) -> Unit,
    onScrubEnd: (Long) -> Unit,
    modifier: Modifier = Modifier,
    hoverPositionMs: Long? = null,
    onHoverPositionChange: (Long?) -> Unit = {},
) {
    var barWidthPx by remember { mutableFloatStateOf(1f) }
    var dragging by remember { mutableStateOf(false) }
    var dragPosMs by remember { mutableLongStateOf(positionMs) }

    val playedFrac = if (durationMs > 0L) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f
    val bufferedFrac = if (durationMs > 0L) (bufferedMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f
    val hoverFrac = if (hoverPositionMs != null && durationMs > 0L) {
        (hoverPositionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
    } else {
        null
    }

    Box(
        modifier = modifier
            .height(28.dp)
            .pcPointerHand()
            .onSizeChanged { barWidthPx = it.width.toFloat().coerceAtLeast(1f) }
            .pointerInput(durationMs) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        val first = event.changes.firstOrNull() ?: continue
                        if (first.type != PointerType.Mouse) continue
                        when (event.type) {
                            PointerEventType.Enter,
                            PointerEventType.Move,
                            -> {
                                if (durationMs > 0L) {
                                    onHoverPositionChange(
                                        WatchPlayerHelpers.computeHoverScrubPositionMs(
                                            pointerX = first.position.x,
                                            barWidthPx = barWidthPx,
                                            durationMs = durationMs,
                                        ),
                                    )
                                }
                            }

                            PointerEventType.Exit -> onHoverPositionChange(null)
                        }
                    }
                }
            }
            .pointerInput(durationMs) {
                detectTapGestures { offset ->
                    if (durationMs <= 0L) return@detectTapGestures
                    val frac = (offset.x / barWidthPx).coerceIn(0f, 1f)
                    onScrubEnd((frac * durationMs).toLong())
                }
            }
            .pointerInput(durationMs) {
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        if (durationMs <= 0L) return@detectHorizontalDragGestures
                        dragging = true
                        val frac = (offset.x / barWidthPx).coerceIn(0f, 1f)
                        dragPosMs = (frac * durationMs).toLong()
                        onScrubStart(dragPosMs)
                    },
                    onHorizontalDrag = { change, _ ->
                        if (durationMs <= 0L) return@detectHorizontalDragGestures
                        change.consume()
                        val frac = (change.position.x / barWidthPx).coerceIn(0f, 1f)
                        dragPosMs = (frac * durationMs).toLong()
                        onScrubMove(dragPosMs)
                    },
                    onDragEnd = {
                        if (dragging) {
                            dragging = false
                            onScrubEnd(dragPosMs)
                        }
                    },
                    onDragCancel = {
                        if (dragging) {
                            dragging = false
                            onScrubEnd(dragPosMs)
                        }
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(20.dp),
        ) {
            val trackH = if (dragging || hoverFrac != null) 5.dp.toPx() else 3.5.dp.toPx()
            val cy = size.height / 2f
            val top = cy - trackH / 2f
            val radius = CornerRadius(trackH / 2f, trackH / 2f)

            // Base track
            drawRoundRect(
                color = Color.White.copy(alpha = 0.24f),
                topLeft = Offset(0f, top),
                size = Size(size.width, trackH),
                cornerRadius = radius,
            )
            // Buffered track
            if (bufferedFrac > 0f) {
                drawRoundRect(
                    color = Color.White.copy(alpha = 0.45f),
                    topLeft = Offset(0f, top),
                    size = Size(size.width * bufferedFrac, trackH),
                    cornerRadius = radius,
                )
            }
            // Hover preview track highlight
            if (hoverFrac != null && hoverFrac > playedFrac) {
                drawRoundRect(
                    color = Color.White.copy(alpha = 0.36f),
                    topLeft = Offset(size.width * playedFrac, top),
                    size = Size(size.width * (hoverFrac - playedFrac), trackH),
                    cornerRadius = radius,
                )
            }
            // Mint played track
            if (playedFrac > 0f) {
                drawRoundRect(
                    color = DarkPcColors.accent,
                    topLeft = Offset(0f, top),
                    size = Size(size.width * playedFrac, trackH),
                    cornerRadius = radius,
                )
            }
            // Subtle crisp vertical chapter tick markers (when 2+ chapters)
            if (durationMs > 0L && chapters.size >= 2) {
                val tickW = 1.5.dp.toPx()
                val tickH = trackH + 4.dp.toPx()
                val tickTop = cy - tickH / 2f
                chapters.forEach { ch ->
                    val chMs = WatchPlayerHelpers.ticksToMs(ch.startPositionTicks)
                    val cf = (chMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
                    if (cf > 0.01f && cf < 0.99f) {
                        val x = size.width * cf
                        drawRoundRect(
                            color = if (cf <= playedFrac) Color.Black.copy(alpha = 0.72f) else Color.White.copy(alpha = 0.72f),
                            topLeft = Offset(x - tickW / 2f, tickTop),
                            size = Size(tickW, tickH),
                            cornerRadius = CornerRadius(tickW / 2f, tickW / 2f),
                        )
                    }
                }
            }
            // Subtle hover cursor tick
            if (hoverFrac != null && !dragging) {
                val hoverTickW = 2.dp.toPx()
                val hoverTickH = trackH + 6.dp.toPx()
                drawRoundRect(
                    color = Color.White.copy(alpha = 0.9f),
                    topLeft = Offset(size.width * hoverFrac - hoverTickW / 2f, cy - hoverTickH / 2f),
                    size = Size(hoverTickW, hoverTickH),
                    cornerRadius = CornerRadius(hoverTickW / 2f, hoverTickW / 2f),
                )
            }
            // Thumb
            val thumbRadius = if (dragging || hoverFrac != null) 7.5.dp.toPx() else 6.dp.toPx()
            drawCircle(
                color = DarkPcColors.accent,
                radius = thumbRadius,
                center = Offset(size.width * playedFrac, cy),
            )
        }
    }
}

@Composable
private fun SkipSegmentPill(
    label: String,
    onSkip: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val skipInteraction = remember { MutableInteractionSource() }
    val dismissInteraction = remember { MutableInteractionSource() }
    Row(
        modifier = modifier
            .pcPressScale(interactionSource = skipInteraction, pressedScale = 0.96f)
            .clip(RoundedCornerShape(999.dp))
            .background(DarkPcColors.surface.copy(alpha = 0.92f))
            .border(1.dp, DarkPcColors.accent, RoundedCornerShape(999.dp)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .pcHoverHighlight()
                .clickable(
                    interactionSource = skipInteraction,
                    indication = ripple(),
                    onClick = onSkip,
                )
                .padding(start = 16.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.FastForward,
                contentDescription = null,
                tint = DarkPcColors.accent,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = label,
                color = Color.White,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }
        Box(
            modifier = Modifier
                .width(1.dp)
                .height(18.dp)
                .background(DarkPcColors.hairline),
        )
        Box(
            modifier = Modifier
                .pcPressScale(interactionSource = dismissInteraction, pressedScale = 0.92f)
                .pcHoverHighlight()
                .clickable(
                    interactionSource = dismissInteraction,
                    indication = ripple(),
                    onClick = onDismiss,
                )
                .padding(start = 9.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = "Dismiss",
                tint = DarkPcColors.textDim,
                modifier = Modifier.size(15.dp),
            )
        }
    }
}

@Composable
private fun WatchScrubPreviewPopup(
    positionMs: Long,
    durationMs: Long,
    trickplay: WatchTrickplayInfo?,
    chapters: List<WatchChapter>,
    tileCache: TrickplayTileCache,
    scrubberLeftPx: Float,
    scrubberWidthPx: Float,
    containerWidthPx: Float,
    bottomClearancePx: Int,
    modifier: Modifier = Modifier,
) {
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
        if (cached != null) {
            tileBitmap = cached
        } else {
            tileBitmap = tileCache.loadTile(f.tileIndex, f.tileUrl)
        }
    }

    val hasThumb = trickplay != null && frame != null
    val thumbWidthDp = 160.dp
    val thumbHeightDp = if (trickplay != null && trickplay.width > 0 && trickplay.height > 0) {
        (160f * (trickplay.height.toFloat() / trickplay.width.toFloat())).coerceIn(72f, 112f).dp
    } else {
        90.dp
    }

    var popupWidthPx by remember { mutableIntStateOf(0) }
    val fallbackCardWidthPx = with(density) { (if (hasThumb) 168.dp else 88.dp).toPx() }
    val cardWidthPx = if (popupWidthPx > 0) popupWidthPx.toFloat() else fallbackCardWidthPx
    val scrubFrac = if (durationMs > 0L) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f
    val thumbCenterX = if (scrubberWidthPx > 1f) {
        scrubberLeftPx + scrubberWidthPx * scrubFrac
    } else {
        containerWidthPx * scrubFrac
    }
    val edgeMarginPx = with(density) { 16.dp.toPx() }
    val maxLeftPx = (containerWidthPx - cardWidthPx - edgeMarginPx).coerceAtLeast(edgeMarginPx)
    val clampedLeftPx = (thumbCenterX - cardWidthPx / 2f).coerceIn(edgeMarginPx, maxLeftPx)
    val bottomPaddingDp = with(density) {
        (bottomClearancePx.takeIf { it > 0 } ?: 92.dp.roundToPx()).toDp() + 6.dp
    }

    Column(
        modifier = modifier
            .padding(bottom = bottomPaddingDp)
            .offset { IntOffset(clampedLeftPx.roundToInt(), 0) }
            .onSizeChanged { popupWidthPx = it.width }
            .widthIn(max = if (hasThumb) 172.dp else 180.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(DarkPcColors.surface.copy(alpha = 0.95f))
            .border(1.dp, DarkPcColors.hairline, RoundedCornerShape(10.dp))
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
                    .background(Color.Black),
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
                            dstSize = IntSize(size.width.roundToInt().coerceAtLeast(1), size.height.roundToInt().coerceAtLeast(1)),
                        )
                    }
                } else {
                    CircularProgressIndicator(
                        color = DarkPcColors.accent,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }

        Text(
            text = WatchPlayerHelpers.formatTimeMs(positionMs),
            color = Color.White,
            style = TabularNumStyle.copy(
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
            ),
            textAlign = TextAlign.Center,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 4.dp),
        )

        if (!chapterTitle.isNullOrBlank()) {
            Text(
                text = chapterTitle,
                color = DarkPcColors.textDim,
                fontSize = 11.sp,
                fontWeight = FontWeight.Normal,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .widthIn(max = thumbWidthDp)
                    .padding(horizontal = 4.dp, vertical = 1.dp),
            )
        }
    }
}

@Composable
private fun PlayerIconCircle(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    sizeDp: Int = 40,
    iconSizeDp: Int = 22,
    busy: Boolean = false,
) {
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .size(sizeDp.dp)
            .pcPressScale(
                interactionSource = interactionSource,
                pressedScale = 0.92f,
                enabled = !busy,
            )
            .clip(CircleShape)
            .background(Color.Black.copy(alpha = 0.46f))
            .pcHoverHighlight(enabled = !busy)
            .clickable(
                enabled = !busy,
                interactionSource = interactionSource,
                indication = ripple(),
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (busy) {
            CircularProgressIndicator(
                color = DarkPcColors.accent,
                strokeWidth = 2.dp,
                modifier = Modifier.size(18.dp),
            )
        } else {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = Color.White,
                modifier = Modifier.size(iconSizeDp.dp),
            )
        }
    }
}

@Composable
private fun PlayerTopPill(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        modifier = Modifier
            .pcPressScale(interactionSource = interactionSource, pressedScale = 0.95f)
            .height(34.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(Color.Black.copy(alpha = 0.56f))
            .border(0.5.dp, Color.White.copy(alpha = 0.22f), RoundedCornerShape(999.dp))
            .pcHoverHighlight()
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(),
                onClick = onClick,
            )
            .padding(horizontal = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = DarkPcColors.accent,
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = label,
            color = Color.White,
            style = TabularNumStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
        )
    }
}

@Composable
private fun PlayerBottomAction(
    icon: ImageVector,
    label: String,
    highlighted: Boolean = false,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        modifier = Modifier
            .pcPressScale(interactionSource = interactionSource, pressedScale = 0.95f)
            .clip(RoundedCornerShape(10.dp))
            .pcHoverHighlight()
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(),
                onClick = onClick,
            )
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = if (highlighted) DarkPcColors.accent else Color.White,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = label,
            color = if (highlighted) DarkPcColors.accent else Color.White,
            style = TabularNumStyle.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
            maxLines = 1,
        )
    }
}

@Composable
private fun DesktopTransportIconButton(
    icon: ImageVector,
    contentDescription: String,
    highlighted: Boolean = false,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(36.dp)
            .clip(CircleShape)
            .background(if (highlighted) DarkPcColors.accentSoft else Color.Transparent)
            .pcHoverHighlight(interactionSource = interactionSource)
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(),
                onClick = onClick,
            ),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (highlighted) DarkPcColors.accent else Color.White,
            modifier = Modifier.size(21.dp),
        )
    }
}

@Composable
private fun DesktopVolumeSlider(
    fraction: Float,
    onFractionChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val safeFrac = fraction.coerceIn(0f, 1f)
    var sliderWidthPx by remember { mutableFloatStateOf(1f) }
    Box(
        modifier = modifier
            .width(84.dp)
            .height(28.dp)
            .pcPointerHand()
            .onSizeChanged { sliderWidthPx = it.width.toFloat().coerceAtLeast(1f) }
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    onFractionChange((offset.x / sliderWidthPx).coerceIn(0f, 1f))
                }
            }
            .pointerInput(Unit) {
                detectHorizontalDragGestures { change, _ ->
                    change.consume()
                    onFractionChange((change.position.x / sliderWidthPx).coerceIn(0f, 1f))
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = 0.24f)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(safeFrac)
                    .fillMaxHeight()
                    .clip(CircleShape)
                    .background(DarkPcColors.accent),
            )
        }
    }
}

@Composable
private fun PlayerGesturePill(
    overlay: GestureOverlayState,
) {
    val reducedMotion = rememberReducedMotion()
    val icon = when (overlay.kind) {
        GestureOverlayKind.BRIGHTNESS -> Icons.Rounded.WbSunny
        GestureOverlayKind.VOLUME -> Icons.AutoMirrored.Rounded.VolumeUp
        GestureOverlayKind.SEEK_BACK -> Icons.Rounded.Replay10
        GestureOverlayKind.SEEK_FORWARD -> Icons.Rounded.Forward10
        GestureOverlayKind.ASPECT -> Icons.Rounded.AspectRatio
        GestureOverlayKind.SPEED -> Icons.Rounded.Speed
    }
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .background(DarkPcColors.surface.copy(alpha = 0.90f))
            .border(0.5.dp, DarkPcColors.hairline, RoundedCornerShape(14.dp))
            .padding(horizontal = 18.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = DarkPcColors.accent,
            modifier = Modifier.size(24.dp),
        )
        Text(
            text = overlay.label,
            color = DarkPcColors.text,
            style = TabularNumStyle.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
        )
        overlay.fraction?.let { frac ->
            val animatedFrac by animateFloatAsState(
                targetValue = frac.coerceIn(0f, 1f),
                animationSpec = PcMotion.floatSpec(PcMotion.FadeFast, reducedMotion),
                label = "playerGestureFrac",
            )
            Box(
                modifier = Modifier
                    .width(96.dp)
                    .height(4.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(DarkPcColors.meterTrack),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(animatedFrac)
                        .fillMaxHeight()
                        .background(DarkPcColors.accent),
                )
            }
        }
    }
}

@Composable
private fun NextEpisodeOverlayCard(
    nextEpisode: WatchNextEpisode,
    countdownSec: Int?,
    onPlayNow: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .widthIn(min = 250.dp, max = 330.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(DarkPcColors.surface.copy(alpha = 0.95f))
            .border(0.5.dp, DarkPcColors.hairline, RoundedCornerShape(16.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            if (countdownSec != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "Next episode in",
                        color = DarkPcColors.accent,
                        style = TabularNumStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                    )
                    RollingNumberText(
                        text = "${countdownSec}s",
                        color = DarkPcColors.accent,
                        style = TabularNumStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                        label = "nextEpisodeCountdown",
                    )
                }
            } else {
                Text(
                    text = "Up next",
                    color = DarkPcColors.accent,
                    style = TabularNumStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                )
            }
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = "Dismiss",
                tint = DarkPcColors.textDim,
                modifier = Modifier
                    .size(18.dp)
                    .clickable(onClick = onCancel),
            )
        }
        Text(
            text = nextEpisode.label.ifBlank { "Next episode" },
            color = DarkPcColors.text,
            fontSize = 14.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PcButton(
                label = "Play now",
                onClick = onPlayNow,
                variant = PcButtonVariant.Primary,
                icon = Icons.Rounded.PlayArrow,
                compact = true,
                modifier = Modifier.weight(1f),
            )
            PcButton(
                label = "Cancel",
                onClick = onCancel,
                variant = PcButtonVariant.Subtle,
                compact = true,
            )
        }
    }
}

@Composable
private fun PlayerErrorOverlay(
    tailscaleRequired: Boolean,
    message: String,
    onRetry: () -> Unit,
    onBack: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 380.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(DarkPcColors.surface)
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = if (tailscaleRequired) Icons.Rounded.WifiOff else Icons.Rounded.Refresh,
                contentDescription = null,
                tint = if (tailscaleRequired) DarkPcColors.warn else DarkPcColors.bad,
                modifier = Modifier.size(32.dp),
            )
            Text(
                text = if (tailscaleRequired) "Tailscale required" else "Playback unavailable",
                color = DarkPcColors.text,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = message,
                color = DarkPcColors.textDim,
                fontSize = 13.5.sp,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                PcButton(
                    label = "Back",
                    onClick = onBack,
                    variant = PcButtonVariant.Subtle,
                    modifier = Modifier.weight(1f),
                )
                PcButton(
                    label = "Retry",
                    onClick = onRetry,
                    variant = PcButtonVariant.Primary,
                    icon = Icons.Rounded.Refresh,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun SyncPlayStatusPill(
    chip: SyncPlayStatusChip,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val dotColor = when (chip.tone) {
        SyncPlayChipTone.OK -> DarkPcColors.accent
        SyncPlayChipTone.WARN -> DarkPcColors.warn
        SyncPlayChipTone.BAD -> DarkPcColors.bad
        SyncPlayChipTone.NEUTRAL -> DarkPcColors.textDim
    }
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        modifier = modifier
            .pcPressScale(interactionSource = interactionSource, pressedScale = 0.95f)
            .height(34.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(DarkPcColors.surface.copy(alpha = 0.88f))
            .border(0.5.dp, DarkPcColors.hairline, RoundedCornerShape(999.dp))
            .pcHoverHighlight()
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(),
                onClick = onClick,
            )
            .padding(horizontal = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Text(
            text = chip.label,
            color = DarkPcColors.text,
            style = TabularNumStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PlayerRoomChatButton(
    unreadCount: Int,
    connected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(999.dp)
    Row(
        modifier = modifier
            .height(34.dp)
            .pcPressScale(interactionSource = interaction, pressedScale = 0.94f)
            .clip(shape)
            .background(Color.Black.copy(alpha = 0.62f))
            .border(0.75.dp, Color.White.copy(alpha = 0.16f), shape)
            .pcPointerHand()
            .clickable(
                interactionSource = interaction,
                indication = ripple(),
                onClick = onClick,
            )
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            imageVector = Icons.Rounded.ChatBubble,
            contentDescription = "Room chat",
            tint = when {
                unreadCount > 0 -> DarkPcColors.accent
                connected -> DarkPcColors.text
                else -> DarkPcColors.textDim
            },
            modifier = Modifier.size(16.dp),
        )
        if (unreadCount > 0) {
            Box(
                modifier = Modifier
                    .defaultMinSize(minWidth = 18.dp, minHeight = 18.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(DarkPcColors.accent)
                    .padding(horizontal = 5.dp, vertical = 1.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (unreadCount > 99) "99+" else unreadCount.toString(),
                    color = DarkPcColors.onAccent,
                    style = TabularNumStyle.copy(
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun PlayerSelectionOverlay(
    sheet: WatchPlayerSheet,
    state: WatchPlayerUiState,
    playbackTickFlow: StateFlow<PlaybackTick>,
    syncPlayState: SyncPlayUiState,
    roomChatState: RoomChatUiState,
    roomChatAvailable: Boolean,
    onOpenRoomChat: () -> Unit,
    onSendRoomChatMessage: (String) -> Boolean,
    onSendRoomChatReaction: (RoomReactionId) -> Boolean,
    onSelectQuality: (String) -> Unit,
    onSelectMediaSource: (String) -> Unit,
    onSelectAudio: (Int) -> Unit,
    onSelectSubtitle: (String?) -> Unit,
    onAdjustSubtitleOffset: (Double) -> Unit,
    onNudgeSubtitleOffsetMs: (Long) -> Unit,
    onResetSubtitleOffset: () -> Unit,
    onOpenSubtitleSync: () -> Unit,
    onCloseSubtitleSync: () -> Unit,
    onRefreshSubtitleCues: () -> Unit,
    onApplyHeardItNowCue: (WatchSubtitleCue) -> Unit,
    onAutoSyncSubtitle: () -> Unit,
    onSaveSubtitleOffset: () -> Unit,
    onRestoreSubtitleBackup: () -> Unit,
    onSelectSubtitleFontSize: (String) -> Unit,
    onSelectSubtitleBgOpacity: (Int) -> Unit,
    onSelectChapter: (Long) -> Unit,
    onOpenSubtitleSearch: (String) -> Unit,
    onCloseSubtitleSearch: () -> Unit,
    onDownloadRemoteSubtitle: (WatchRemoteSubtitle) -> Unit,
    onSelectSpeed: (Float) -> Unit,
    onSelectAspectMode: (PlayerAspectMode) -> Unit,
    onSelectAudioBoostDb: (Int) -> Unit,
    onSelectSleepTimer: (SleepTimerPreset) -> Unit,
    onRefreshSyncPlayGroups: () -> Unit,
    onCreateSyncPlayGroup: () -> Unit,
    onJoinSyncPlayGroup: (String) -> Unit,
    onQueueCurrentItemInSyncPlay: () -> Unit,
    onLeaveSyncPlayGroup: () -> Unit,
    onDismiss: () -> Unit,
) {
    val windowInfo = LocalPcWindowInfo.current
    val dockSidePanel = windowInfo.isDesktopLayout
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = if (dockSidePanel) 0.44f else 0.72f))
            .clickable(onClick = onDismiss),
        contentAlignment = if (dockSidePanel) Alignment.CenterEnd else Alignment.Center,
    ) {
        Column(
            modifier = if (dockSidePanel) {
                val drawerShape = RoundedCornerShape(topStart = 16.dp, bottomStart = 16.dp)
                Modifier
                    .width(400.dp)
                    .fillMaxHeight()
                    .clip(drawerShape)
                    .background(DarkPcColors.surface)
                    .border(
                        width = 0.5.dp,
                        color = DarkPcColors.hairline,
                        shape = drawerShape,
                    )
                    .safeDrawingPadding()
                    .imePadding()
                    .clickable(enabled = false) {}
                    .padding(20.dp)
            } else {
                Modifier
                    .widthIn(min = 320.dp, max = 580.dp)
                    .fillMaxHeight(0.84f)
                    .imePadding()
                    .clip(RoundedCornerShape(16.dp))
                    .background(DarkPcColors.surface)
                    .clickable(enabled = false) {}
                    .padding(18.dp)
            },
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (sheet == WatchPlayerSheet.TRACKS && (state.subtitleSearchOpen || state.subtitleSyncOpen)) {
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(CircleShape)
                                .background(DarkPcColors.surfaceRaised)
                                .clickable {
                                    if (state.subtitleSearchOpen) {
                                        onCloseSubtitleSearch()
                                    } else {
                                        onCloseSubtitleSync()
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = "Back to tracks",
                                tint = DarkPcColors.text,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                    val sheetTitle = when (sheet) {
                        WatchPlayerSheet.QUALITY -> if (state.mediaSources.size > 1) "Version & Quality" else "Video quality"
                        WatchPlayerSheet.TRACKS -> when {
                            state.subtitleSearchOpen -> "Online subtitles"
                            state.subtitleSyncOpen -> "Subtitle sync"
                            else -> "Audio & Subtitles"
                        }
                        WatchPlayerSheet.CHAPTERS -> "Chapters"
                        WatchPlayerSheet.SPEED -> "Playback controls"
                        WatchPlayerSheet.SYNCPLAY -> "Watch together"
                        WatchPlayerSheet.ROOM_CHAT -> "Room chat"
                        WatchPlayerSheet.NONE -> ""
                    }
                    if (sheet == WatchPlayerSheet.ROOM_CHAT) {
                        val dotColor = when (roomChatState.status) {
                            RoomChannelStatus.CONNECTED -> DarkPcColors.accent
                            RoomChannelStatus.RECONNECTING -> DarkPcColors.warn
                            RoomChannelStatus.CONNECTING, RoomChannelStatus.IDLE -> DarkPcColors.textFaint
                        }
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(dotColor),
                        )
                    }
                    Text(
                        text = sheetTitle,
                        color = DarkPcColors.text,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (sheet == WatchPlayerSheet.SYNCPLAY && !syncPlayState.joined) {
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(CircleShape)
                                .background(DarkPcColors.surfaceRaised)
                                .clickable(enabled = !syncPlayState.loadingGroups, onClick = onRefreshSyncPlayGroups),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (syncPlayState.loadingGroups) {
                                CircularProgressIndicator(
                                    color = DarkPcColors.accent,
                                    strokeWidth = 2.dp,
                                    modifier = Modifier.size(15.dp),
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = "Refresh groups",
                                    tint = DarkPcColors.textDim,
                                    modifier = Modifier.size(17.dp),
                                )
                            }
                        }
                    }
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(DarkPcColors.surfaceRaised)
                            .clickable(onClick = onDismiss),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Close",
                            tint = DarkPcColors.textDim,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }

            when (sheet) {
                WatchPlayerSheet.QUALITY -> {
                    LazyColumn(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (state.mediaSources.size > 1) {
                            item(key = "hdr_versions") {
                                Text(
                                    text = "Version",
                                    color = DarkPcColors.textDim,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.padding(top = 2.dp, bottom = 2.dp),
                                )
                            }
                            items(state.mediaSources, key = { "ms:${it.id}" }) { src ->
                                PlayerSheetOptionRow(
                                    label = src.label.ifBlank { src.name },
                                    selected = src.id == state.mediaSourceId,
                                    onClick = { onSelectMediaSource(src.id) },
                                )
                            }
                            item(key = "hdr_quality") {
                                Text(
                                    text = "Stream quality",
                                    color = DarkPcColors.textDim,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.padding(top = 8.dp, bottom = 2.dp),
                                )
                            }
                        }
                        items(state.qualityOptions, key = { it.id }) { opt ->
                            PlayerSheetOptionRow(
                                label = opt.label,
                                selected = opt.id == state.selectedQualityId,
                                onClick = { onSelectQuality(opt.id) },
                            )
                        }
                    }
                }

                WatchPlayerSheet.SPEED -> {
                    LazyColumn(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        item(key = "ctrl_speed") {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Speed,
                                        contentDescription = null,
                                        tint = DarkPcColors.textDim,
                                        modifier = Modifier.size(15.dp),
                                    )
                                    Text(
                                        text = "Playback speed",
                                        color = DarkPcColors.textDim,
                                        fontSize = 12.5.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    items(WatchPlayerHelpers.SPEED_OPTIONS, key = { "spd:$it" }) { spd ->
                                        val sel = state.playbackSpeed == spd
                                        PlayerControlChip(
                                            label = WatchPlayerHelpers.formatSpeed(spd),
                                            selected = sel,
                                            onClick = { onSelectSpeed(spd) },
                                        )
                                    }
                                }
                            }
                        }
                        item(key = "ctrl_aspect") {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.AspectRatio,
                                        contentDescription = null,
                                        tint = DarkPcColors.textDim,
                                        modifier = Modifier.size(15.dp),
                                    )
                                    Text(
                                        text = "Aspect ratio",
                                        color = DarkPcColors.textDim,
                                        fontSize = 12.5.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    items(PlayerAspectMode.entries, key = { "asp:${it.name}" }) { mode ->
                                        PlayerControlChip(
                                            label = mode.label,
                                            selected = state.aspectMode == mode,
                                            onClick = { onSelectAspectMode(mode) },
                                        )
                                    }
                                }
                            }
                        }
                        item(key = "ctrl_boost") {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.GraphicEq,
                                        contentDescription = null,
                                        tint = DarkPcColors.textDim,
                                        modifier = Modifier.size(15.dp),
                                    )
                                    Text(
                                        text = "Audio boost",
                                        color = DarkPcColors.textDim,
                                        fontSize = 12.5.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    items(WatchPlayerHelpers.AUDIO_BOOST_DB_OPTIONS, key = { "bst:$it" }) { db ->
                                        PlayerControlChip(
                                            label = if (db == 0) "Off" else "+$db dB",
                                            selected = state.audioBoostDb == db,
                                            onClick = { onSelectAudioBoostDb(db) },
                                        )
                                    }
                                }
                            }
                        }
                        item(key = "ctrl_sleep") {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Bedtime,
                                        contentDescription = null,
                                        tint = DarkPcColors.textDim,
                                        modifier = Modifier.size(15.dp),
                                    )
                                    val sleepRem = WatchPlayerHelpers.formatSleepTimerShort(
                                        state.sleepTimerPreset,
                                        state.sleepTimerRemainingSec,
                                    )
                                    Text(
                                        text = if (sleepRem != null) "Sleep timer ($sleepRem left)" else "Sleep timer",
                                        color = DarkPcColors.textDim,
                                        fontSize = 12.5.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    items(SleepTimerPreset.entries, key = { "slp:${it.name}" }) { preset ->
                                        PlayerControlChip(
                                            label = preset.label,
                                            selected = state.sleepTimerPreset == preset,
                                            onClick = { onSelectSleepTimer(preset) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                WatchPlayerSheet.CHAPTERS -> {
                    val chapterTick by playbackTickFlow.collectAsStateWithLifecycle()
                    val activeIdx = WatchPlayerHelpers.activeChapterIndex(
                        state.chapters,
                        chapterTick.positionMs,
                    )
                    LazyColumn(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        itemsIndexed(
                            items = state.chapters,
                            key = { idx, ch -> "ch_${idx}_${ch.startPositionTicks}" },
                        ) { idx, chapter ->
                            val isActive = idx == activeIdx
                            val startMs = WatchPlayerHelpers.ticksToMs(chapter.startPositionTicks)
                            val timeStr = WatchPlayerHelpers.formatTimeMs(startMs)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (isActive) DarkPcColors.accentSoft else DarkPcColors.surfaceRaised)
                                    .clickable { onSelectChapter(startMs) }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                if (!chapter.imageUrl.isNullOrBlank()) {
                                    Box(
                                        modifier = Modifier
                                            .width(92.dp)
                                            .aspectRatio(16f / 9f)
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(Color.Black),
                                    ) {
                                        AsyncImage(
                                            model = chapter.imageUrl,
                                            contentDescription = chapter.name,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier.fillMaxSize(),
                                        )
                                    }
                                } else {
                                    Box(
                                        modifier = Modifier
                                            .size(width = 34.dp, height = 28.dp)
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(
                                                if (isActive) DarkPcColors.accent.copy(alpha = 0.22f)
                                                else DarkPcColors.surface,
                                            ),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = String.format(java.util.Locale.US, "%02d", idx + 1),
                                            color = if (isActive) DarkPcColors.accent else DarkPcColors.textFaint,
                                            style = TabularNumStyle.copy(
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.Medium,
                                            ),
                                        )
                                    }
                                }
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = chapter.name.ifBlank { "Chapter ${idx + 1}" },
                                        color = if (isActive) DarkPcColors.accent else DarkPcColors.text,
                                        fontSize = 13.5.sp,
                                        fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Medium,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = timeStr,
                                        color = if (isActive) DarkPcColors.accent.copy(alpha = 0.85f) else DarkPcColors.textDim,
                                        style = TabularNumStyle.copy(fontSize = 12.sp),
                                    )
                                }
                                if (isActive) {
                                    Icon(
                                        imageVector = Icons.Rounded.PlayArrow,
                                        contentDescription = "Current chapter",
                                        tint = DarkPcColors.accent,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                WatchPlayerSheet.TRACKS -> {
                    if (state.subtitleSearchOpen) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                items(WatchPlayerHelpers.SUBTITLE_LANGUAGES, key = { it.first }) { (code, label) ->
                                    val selected = state.subtitleSearchLanguage.equals(code, ignoreCase = true)
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(if (selected) DarkPcColors.accentSoft else DarkPcColors.surfaceRaised)
                                            .clickable(enabled = !state.subtitleSearchLoading) {
                                                onOpenSubtitleSearch(code)
                                            }
                                            .padding(horizontal = 12.dp, vertical = 6.dp),
                                    ) {
                                        Text(
                                            text = label,
                                            color = if (selected) DarkPcColors.accent else DarkPcColors.textDim,
                                            fontSize = 12.5.sp,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                        )
                                    }
                                }
                            }

                            if (!state.subtitleSearchError.isNullOrBlank()) {
                                Text(
                                    text = state.subtitleSearchError,
                                    color = DarkPcColors.bad,
                                    fontSize = 12.5.sp,
                                )
                            }

                            when {
                                state.subtitleSearchLoading -> {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .weight(1f),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        CircularProgressIndicator(
                                            color = DarkPcColors.accent,
                                            strokeWidth = 2.5.dp,
                                            modifier = Modifier.size(26.dp),
                                        )
                                    }
                                }
                                state.subtitleSearchResults.isEmpty() -> {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .weight(1f),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = "No online subtitles found for this language",
                                            color = DarkPcColors.textDim,
                                            fontSize = 13.sp,
                                        )
                                    }
                                }
                                else -> {
                                    LazyColumn(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        items(state.subtitleSearchResults, key = { it.id }) { sub ->
                                            val downloading = state.downloadingSubtitleId == sub.id
                                            val meta = WatchPlayerHelpers.formatSubtitleMeta(sub)
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clip(RoundedCornerShape(10.dp))
                                                    .background(DarkPcColors.surfaceRaised)
                                                    .clickable(enabled = state.downloadingSubtitleId == null) {
                                                        onDownloadRemoteSubtitle(sub)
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
                                                                    .clip(RoundedCornerShape(999.dp))
                                                                    .background(DarkPcColors.accentSoft)
                                                                    .padding(horizontal = 7.dp, vertical = 2.dp),
                                                            ) {
                                                                Text(
                                                                    text = "Exact match",
                                                                    color = DarkPcColors.accent,
                                                                    fontSize = 10.5.sp,
                                                                    fontWeight = FontWeight.Medium,
                                                                )
                                                            }
                                                        }
                                                        Text(
                                                            text = sub.name.ifBlank { "Subtitle" },
                                                            color = DarkPcColors.text,
                                                            fontSize = 13.sp,
                                                            fontWeight = FontWeight.Medium,
                                                            maxLines = 2,
                                                            overflow = TextOverflow.Ellipsis,
                                                        )
                                                    }
                                                    if (meta.isNotEmpty()) {
                                                        Text(
                                                            text = meta,
                                                            color = DarkPcColors.textDim,
                                                            style = TabularNumStyle.copy(fontSize = 11.5.sp),
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis,
                                                        )
                                                    }
                                                }
                                                if (downloading) {
                                                    CircularProgressIndicator(
                                                        color = DarkPcColors.accent,
                                                        strokeWidth = 2.dp,
                                                        modifier = Modifier.size(18.dp),
                                                    )
                                                } else {
                                                    Icon(
                                                        imageVector = Icons.Rounded.Download,
                                                        contentDescription = "Download subtitle",
                                                        tint = if (sub.isHashMatch) DarkPcColors.accent else DarkPcColors.textDim,
                                                        modifier = Modifier.size(18.dp),
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } else if (state.subtitleSyncOpen) {
                        SubtitleSyncSheetContent(
                            state = state,
                            onNudgeOffsetMs = onNudgeSubtitleOffsetMs,
                            onResetOffset = onResetSubtitleOffset,
                            onAutoSync = onAutoSyncSubtitle,
                            onSaveToFile = onSaveSubtitleOffset,
                            onRestoreBackup = onRestoreSubtitleBackup,
                            onRefreshCues = onRefreshSubtitleCues,
                            onTapHeardItNowCue = onApplyHeardItNowCue,
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                        )
                    } else {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            // Left column: Audio
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight(),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Audiotrack,
                                        contentDescription = null,
                                        tint = DarkPcColors.textDim,
                                        modifier = Modifier.size(15.dp),
                                    )
                                    Text(
                                        text = "Audio",
                                        color = DarkPcColors.textDim,
                                        fontSize = 12.5.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                                if (state.audioTracks.isEmpty()) {
                                    Text(
                                        text = "Default audio",
                                        color = DarkPcColors.textFaint,
                                        fontSize = 13.sp,
                                        modifier = Modifier.padding(top = 6.dp),
                                    )
                                } else {
                                    LazyColumn(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        items(state.audioTracks, key = { it.id }) { track ->
                                            PlayerSheetOptionRow(
                                                label = track.label,
                                                selected = state.selectedAudioIndex == track.index,
                                                onClick = { onSelectAudio(track.index) },
                                            )
                                        }
                                    }
                                }
                            }

                            // Right column: Subtitles + Search online subtitles
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight(),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Subtitles,
                                        contentDescription = null,
                                        tint = DarkPcColors.textDim,
                                        modifier = Modifier.size(15.dp),
                                    )
                                    Text(
                                        text = "Subtitles",
                                        color = DarkPcColors.textDim,
                                        fontSize = 12.5.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                                LazyColumn(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    item(key = "sub_off") {
                                        PlayerSheetOptionRow(
                                            label = "Off",
                                            selected = state.selectedSubtitleId == null,
                                            onClick = { onSelectSubtitle(null) },
                                        )
                                    }
                                    items(state.subtitleTracks, key = { it.id }) { sub ->
                                        PlayerSheetOptionRow(
                                            label = sub.label,
                                            selected = state.selectedSubtitleId == sub.id,
                                            onClick = { onSelectSubtitle(sub.id) },
                                        )
                                    }
                                    if (!state.isOffline && state.jellyfinItemId.isNotBlank()) {
                                        item(key = "sub_search_online") {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clip(RoundedCornerShape(10.dp))
                                                    .background(DarkPcColors.surfaceRaised)
                                                    .border(0.5.dp, DarkPcColors.hairline, RoundedCornerShape(10.dp))
                                                    .clickable { onOpenSubtitleSearch(state.subtitleSearchLanguage) }
                                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Rounded.Search,
                                                    contentDescription = null,
                                                    tint = DarkPcColors.accent,
                                                    modifier = Modifier.size(16.dp),
                                                )
                                                Text(
                                                    text = "Search online subtitles",
                                                    color = DarkPcColors.text,
                                                    fontSize = 13.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // Compact Subtitle Sync & Style bar (live millisecond offset + full Sync tools sheet)
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(DarkPcColors.surfaceRaised)
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (!state.isOffline && state.selectedSubtitleId != null) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = "Sync ${WatchPlayerHelpers.formatSubtitleOffsetShort(state.subtitleOffsetMs)}",
                                        color = if (state.subtitleOffsetMs != 0L) {
                                            DarkPcColors.accent
                                        } else {
                                            DarkPcColors.textDim
                                        },
                                        style = TabularNumStyle.copy(
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Medium,
                                        ),
                                    )
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                    ) {
                                        if (state.subtitleAutoSyncBusy || state.subtitleSaveBusy || state.subtitleRestoreBusy) {
                                            CircularProgressIndicator(
                                                color = DarkPcColors.accent,
                                                strokeWidth = 2.dp,
                                                modifier = Modifier.size(16.dp),
                                            )
                                        } else {
                                            PlayerMiniStepChip("-0.5s") { onAdjustSubtitleOffset(-0.5) }
                                            PlayerMiniStepChip("-0.1s") { onAdjustSubtitleOffset(-0.1) }
                                            if (state.subtitleOffsetMs != 0L) {
                                                PlayerMiniStepChip("Reset") { onResetSubtitleOffset() }
                                            }
                                            PlayerMiniStepChip("+0.1s") { onAdjustSubtitleOffset(0.1) }
                                            PlayerMiniStepChip("+0.5s") { onAdjustSubtitleOffset(0.5) }
                                        }
                                        Row(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(DarkPcColors.accentSoft)
                                                .border(
                                                    0.5.dp,
                                                    DarkPcColors.accent.copy(alpha = 0.45f),
                                                    RoundedCornerShape(8.dp),
                                                )
                                                .clickable(onClick = onOpenSubtitleSync)
                                                .padding(horizontal = 8.dp, vertical = 5.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                                        ) {
                                            Text(
                                                text = "Sync tools",
                                                color = DarkPcColors.accent,
                                                fontSize = 11.5.sp,
                                                fontWeight = FontWeight.Medium,
                                            )
                                            Icon(
                                                imageVector = Icons.Rounded.ChevronRight,
                                                contentDescription = "Open subtitle sync tools",
                                                tint = DarkPcColors.accent,
                                                modifier = Modifier.size(14.dp),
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
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    Text(
                                        text = "Size",
                                        color = DarkPcColors.textFaint,
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    WatchPlayerHelpers.SUBTITLE_FONT_SIZE_PRESETS.forEach { (key, lbl) ->
                                        PlayerControlChip(
                                            label = lbl,
                                            selected = state.subtitleFontSize.equals(key, ignoreCase = true),
                                            compact = true,
                                            onClick = { onSelectSubtitleFontSize(key) },
                                        )
                                    }
                                }
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    Text(
                                        text = "Bg",
                                        color = DarkPcColors.textFaint,
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    WatchPlayerHelpers.SUBTITLE_BG_OPACITY_PRESETS.forEach { (alpha, lbl) ->
                                        PlayerControlChip(
                                            label = lbl,
                                            selected = state.subtitleBgOpacity == alpha,
                                            compact = true,
                                            onClick = { onSelectSubtitleBgOpacity(alpha) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                WatchPlayerSheet.SYNCPLAY -> {
                    SyncPlaySheetContent(
                        playerState = state,
                        syncPlayState = syncPlayState,
                        roomChatUnreadCount = roomChatState.unreadCount,
                        onOpenRoomChat = if (roomChatAvailable) onOpenRoomChat else null,
                        onCreateGroup = onCreateSyncPlayGroup,
                        onJoinGroup = onJoinSyncPlayGroup,
                        onQueueCurrentItem = onQueueCurrentItemInSyncPlay,
                        onLeaveGroup = onLeaveSyncPlayGroup,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    )
                }

                WatchPlayerSheet.ROOM_CHAT -> {
                    RoomChatPanelContent(
                        state = roomChatState,
                        onSendMessage = onSendRoomChatMessage,
                        onSendReaction = onSendRoomChatReaction,
                        colors = DarkPcColors,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    )
                }

                WatchPlayerSheet.NONE -> {}
            }
        }
    }
}

@Composable
private fun SubtitleSyncSheetContent(
    state: WatchPlayerUiState,
    onNudgeOffsetMs: (Long) -> Unit,
    onResetOffset: () -> Unit,
    onAutoSync: () -> Unit,
    onSaveToFile: () -> Unit,
    onRestoreBackup: () -> Unit,
    onRefreshCues: () -> Unit,
    onTapHeardItNowCue: (WatchSubtitleCue) -> Unit,
    modifier: Modifier = Modifier,
) {
    val activeTrack = state.subtitleTracks.firstOrNull { it.id == state.selectedSubtitleId }
    val anyFileOpBusy = state.subtitleAutoSyncBusy || state.subtitleSaveBusy || state.subtitleRestoreBusy

    LazyColumn(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // 1. Auto-Sync with Audio (ffsubsync on server)
        item(key = "sync_auto_card") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(DarkPcColors.surfaceRaised)
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = activeTrack?.label ?: "Active subtitle",
                        color = DarkPcColors.text,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (state.subtitleCanWriteFile) "External file" else "Live preview",
                        color = DarkPcColors.textFaint,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }

                val canRunAutoSync = state.subtitleCanWriteFile && !anyFileOpBusy
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(
                            when {
                                state.subtitleAutoSyncBusy -> DarkPcColors.accentSoft
                                canRunAutoSync -> DarkPcColors.accent
                                else -> DarkPcColors.surface
                            },
                        )
                        .clickable(enabled = canRunAutoSync, onClick = onAutoSync)
                        .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    if (state.subtitleAutoSyncBusy) {
                        CircularProgressIndicator(
                            color = DarkPcColors.accent,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Syncing with audio…",
                            color = DarkPcColors.accent,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.GraphicEq,
                            contentDescription = null,
                            tint = if (canRunAutoSync) DarkPcColors.onAccent else DarkPcColors.textFaint,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Auto-Sync with Audio",
                            color = if (canRunAutoSync) DarkPcColors.onAccent else DarkPcColors.textFaint,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }

                if (!state.subtitleCanWriteFile) {
                    Text(
                        text = "Auto-sync and Save to .srt apply to external subtitle files on local HDD.",
                        color = DarkPcColors.textFaint,
                        fontSize = 11.5.sp,
                    )
                }

                state.subtitleAutoSyncResultText?.takeIf { it.isNotBlank() }?.let { resultText ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = null,
                            tint = DarkPcColors.accent,
                            modifier = Modifier.size(15.dp),
                        )
                        Text(
                            text = resultText,
                            color = DarkPcColors.accent,
                            style = TabularNumStyle.copy(
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                            ),
                        )
                    }
                }
            }
        }

        // 2. Coarse + Fine nudge controls + Save to .srt / Undo (.orig)
        item(key = "sync_nudge_card") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(DarkPcColors.surfaceRaised)
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "Offset",
                        color = DarkPcColors.textDim,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = WatchPlayerHelpers.formatSubtitleOffsetMs(state.subtitleOffsetMs),
                        color = if (state.subtitleOffsetMs != 0L) DarkPcColors.accent else DarkPcColors.text,
                        style = TabularNumStyle.copy(
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val steps = listOf(
                        "-5s" to -5_000L,
                        "-0.5s" to -500L,
                        "-0.1s" to -100L,
                        "Reset" to 0L,
                        "+0.1s" to 100L,
                        "+0.5s" to 500L,
                        "+5s" to 5_000L,
                    )
                    steps.forEach { (label, deltaMs) ->
                        val isReset = deltaMs == 0L
                        val activeReset = isReset && state.subtitleOffsetMs != 0L
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (activeReset) DarkPcColors.accentSoft else DarkPcColors.surface)
                                .border(
                                    0.5.dp,
                                    if (activeReset) DarkPcColors.accent.copy(alpha = 0.5f) else DarkPcColors.hairline,
                                    RoundedCornerShape(8.dp),
                                )
                                .clickable(enabled = !anyFileOpBusy) {
                                    if (isReset) onResetOffset() else onNudgeOffsetMs(deltaMs)
                                }
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = label,
                                color = if (activeReset) DarkPcColors.accent else DarkPcColors.text,
                                style = TabularNumStyle.copy(
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Medium,
                                ),
                                maxLines = 1,
                            )
                        }
                    }
                }

                if (state.subtitleCanShiftFile || state.subtitleHasBackup) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (state.subtitleCanShiftFile) {
                            val canSave = state.subtitleOffsetMs != 0L && !anyFileOpBusy
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(38.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (canSave) DarkPcColors.accentSoft else DarkPcColors.surface)
                                    .border(
                                        0.5.dp,
                                        if (canSave) DarkPcColors.accent.copy(alpha = 0.5f) else DarkPcColors.hairline,
                                        RoundedCornerShape(10.dp),
                                    )
                                    .clickable(enabled = canSave, onClick = onSaveToFile)
                                    .padding(horizontal = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center,
                            ) {
                                if (state.subtitleSaveBusy) {
                                    CircularProgressIndicator(
                                        color = DarkPcColors.accent,
                                        strokeWidth = 2.dp,
                                        modifier = Modifier.size(14.dp),
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                }
                                Text(
                                    text = if (state.subtitleSaveBusy) "Saving…" else "Save to .srt",
                                    color = if (canSave || state.subtitleSaveBusy) DarkPcColors.accent else DarkPcColors.textFaint,
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }

                        if (state.subtitleHasBackup) {
                            val canRestore = !anyFileOpBusy
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(38.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(DarkPcColors.warnSoft)
                                    .border(
                                        0.5.dp,
                                        DarkPcColors.warn.copy(alpha = 0.45f),
                                        RoundedCornerShape(10.dp),
                                    )
                                    .clickable(enabled = canRestore, onClick = onRestoreBackup)
                                    .padding(horizontal = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center,
                            ) {
                                if (state.subtitleRestoreBusy) {
                                    CircularProgressIndicator(
                                        color = DarkPcColors.warn,
                                        strokeWidth = 2.dp,
                                        modifier = Modifier.size(14.dp),
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                }
                                Text(
                                    text = if (state.subtitleRestoreBusy) "Restoring…" else "Undo (.orig)",
                                    color = DarkPcColors.warn,
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                    }
                }
            }
        }

        // 3. "Heard it now" 1-tap sync section
        item(key = "sync_heard_header") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "Heard it now",
                        color = DarkPcColors.textDim,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "Tap the line you just heard to sync immediately",
                        color = DarkPcColors.textFaint,
                        fontSize = 11.5.sp,
                    )
                }
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .background(DarkPcColors.surfaceRaised)
                        .clickable(enabled = !state.subtitleCuesLoading, onClick = onRefreshCues),
                    contentAlignment = Alignment.Center,
                ) {
                    if (state.subtitleCuesLoading) {
                        CircularProgressIndicator(
                            color = DarkPcColors.accent,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(14.dp),
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "Refresh nearby lines",
                            tint = DarkPcColors.textDim,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }

        if (state.subtitleCuesError != null) {
            item(key = "sync_cues_error") {
                Text(
                    text = state.subtitleCuesError,
                    color = DarkPcColors.bad,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
            }
        } else if (!state.subtitleCuesLoading && state.subtitleCues.isEmpty()) {
            item(key = "sync_cues_empty") {
                Text(
                    text = "No nearby dialogue lines found at this timestamp.",
                    color = DarkPcColors.textFaint,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
            }
        } else {
            items(state.subtitleCues, key = { "cue:${it.index}:${it.startMs}" }) { cue ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(DarkPcColors.surfaceRaised)
                        .border(0.5.dp, DarkPcColors.hairline, RoundedCornerShape(10.dp))
                        .clickable(enabled = !anyFileOpBusy) { onTapHeardItNowCue(cue) }
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(DarkPcColors.surface)
                            .padding(horizontal = 7.dp, vertical = 3.dp),
                    ) {
                        Text(
                            text = WatchPlayerHelpers.formatTimeMs(cue.startMs),
                            color = DarkPcColors.textDim,
                            style = TabularNumStyle.copy(
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Medium,
                            ),
                        )
                    }
                    Text(
                        text = cue.text,
                        color = DarkPcColors.text,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Normal,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "Sync",
                        color = DarkPcColors.accent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
    }
}

@Composable
private fun SyncPlaySheetContent(
    playerState: WatchPlayerUiState,
    syncPlayState: SyncPlayUiState,
    roomChatUnreadCount: Int = 0,
    onOpenRoomChat: (() -> Unit)? = null,
    onCreateGroup: () -> Unit,
    onJoinGroup: (String) -> Unit,
    onQueueCurrentItem: () -> Unit,
    onLeaveGroup: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!syncPlayState.error.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(DarkPcColors.badSoft)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Text(
                    text = syncPlayState.error,
                    color = DarkPcColors.bad,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }

        if (syncPlayState.joined) {
            // Active group status card (#1F1F1F raised surface inside #141414 sheet)
            val chip = syncPlayState.statusChip
            val dotColor = when (chip?.tone) {
                SyncPlayChipTone.OK -> DarkPcColors.accent
                SyncPlayChipTone.WARN -> DarkPcColors.warn
                SyncPlayChipTone.BAD -> DarkPcColors.bad
                else -> DarkPcColors.textDim
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(DarkPcColors.surfaceRaised)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = syncPlayState.groupName?.ifBlank { "SyncPlay group" } ?: "SyncPlay group",
                        color = DarkPcColors.text,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (chip != null) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = chip.label,
                                color = dotColor,
                                style = TabularNumStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                            )
                        }
                    }
                }

                val telemetryParts = buildList {
                    syncPlayState.pingMs?.let { add("Ping $it ms") }
                    if (syncPlayState.groupState == SyncPlayGroupState.PLAYING) {
                        val sign = if (syncPlayState.driftMs > 0) "+" else ""
                        add("Drift $sign${syncPlayState.driftMs} ms")
                    }
                    if (playerState.isOffline) {
                        add("Offline copy")
                    }
                }
                if (syncPlayState.connectionStatus == SyncPlayConnectionStatus.RECONNECTING) {
                    Text(
                        text = "Connection dropped — automatically rejoining…",
                        color = DarkPcColors.warn,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                } else if (telemetryParts.isNotEmpty()) {
                    Text(
                        text = telemetryParts.joinToString(" · "),
                        color = DarkPcColors.textDim,
                        style = TabularNumStyle.copy(fontSize = 12.sp),
                        maxLines = 1,
                    )
                }
            }

            Text(
                text = "In this group (${syncPlayState.participants.size})",
                color = DarkPcColors.textDim,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
            )

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(DarkPcColors.surfaceRaised),
            ) {
                itemsIndexed(
                    items = syncPlayState.participants,
                    key = { idx, name -> "${idx}_$name" },
                ) { idx, member ->
                    val isSelf = member.equals(syncPlayState.selfUserName, ignoreCase = true)
                    val displayName = SyncPlayHelpers.formatDisplayName(member)
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Person,
                                contentDescription = null,
                                tint = if (isSelf) DarkPcColors.accent else DarkPcColors.textDim,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = if (isSelf) "$displayName (you)" else displayName,
                                color = DarkPcColors.text,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.weight(1f),
                            )
                            val roleLabel = when {
                                isSelf && syncPlayState.isLocalBuffering -> "Buffering"
                                syncPlayState.groupState == SyncPlayGroupState.PLAYING -> "Synced"
                                syncPlayState.groupState == SyncPlayGroupState.WAITING -> "Waiting"
                                syncPlayState.groupState == SyncPlayGroupState.PAUSED -> "Paused"
                                else -> "Ready"
                            }
                            Text(
                                text = roleLabel,
                                color = if (roleLabel == "Synced") DarkPcColors.accent else DarkPcColors.textFaint,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                        if (idx < syncPlayState.participants.lastIndex) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp)
                                    .height(0.5.dp)
                                    .background(DarkPcColors.hairline),
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (onOpenRoomChat != null) {
                    val chatLabel = if (roomChatUnreadCount > 0) {
                        "Room chat ($roomChatUnreadCount)"
                    } else {
                        "Room chat"
                    }
                    PcButton(
                        label = chatLabel,
                        onClick = onOpenRoomChat,
                        variant = PcButtonVariant.Subtle,
                        icon = Icons.Rounded.ChatBubble,
                        compact = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (syncPlayState.groupState == SyncPlayGroupState.IDLE && playerState.jellyfinItemId.isNotBlank()) {
                    PcButton(
                        label = "Load this video",
                        onClick = onQueueCurrentItem,
                        variant = PcButtonVariant.Primary,
                        icon = Icons.Rounded.PlayArrow,
                        compact = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                PcButton(
                    label = "Leave group",
                    onClick = onLeaveGroup,
                    variant = PcButtonVariant.Danger,
                    compact = true,
                    modifier = Modifier.weight(1f),
                )
            }
        } else {
            // Not joined: Create a group or join an existing open group
            PcButton(
                label = "Start group for this video",
                onClick = onCreateGroup,
                variant = PcButtonVariant.Primary,
                icon = Icons.Rounded.Add,
                busy = syncPlayState.busy,
                enabled = !syncPlayState.busy && playerState.jellyfinItemId.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            )

            Text(
                text = "Open groups",
                color = DarkPcColors.textDim,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
            )

            when {
                syncPlayState.loadingGroups && syncPlayState.openGroups.isEmpty() -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(
                            color = DarkPcColors.accent,
                            strokeWidth = 2.5.dp,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
                syncPlayState.openGroups.isEmpty() -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "No open groups right now",
                            color = DarkPcColors.textFaint,
                            fontSize = 13.sp,
                        )
                    }
                }
                else -> {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(syncPlayState.openGroups, key = { it.groupId }) { grp ->
                            val stateToneColor = when (grp.parsedState) {
                                SyncPlayGroupState.PLAYING -> DarkPcColors.accent
                                SyncPlayGroupState.WAITING -> DarkPcColors.warn
                                else -> DarkPcColors.textDim
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(DarkPcColors.surfaceRaised)
                                    .clickable(enabled = !syncPlayState.busy) {
                                        onJoinGroup(grp.groupId)
                                    }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Group,
                                    contentDescription = null,
                                    tint = DarkPcColors.textDim,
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
                                            text = grp.groupName.ifBlank { "SyncPlay group" },
                                            color = DarkPcColors.text,
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false),
                                        )
                                        Text(
                                            text = grp.state,
                                            color = stateToneColor,
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.Medium,
                                        )
                                    }
                                    Text(
                                        text = SyncPlayHelpers.formatGroupSubtitle(grp, syncPlayState.selfUserName),
                                        color = DarkPcColors.textFaint,
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Text(
                                    text = "Join",
                                    color = DarkPcColors.accent,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                                Icon(
                                    imageVector = Icons.Rounded.ChevronRight,
                                    contentDescription = "Join group",
                                    tint = DarkPcColors.textFaint,
                                    modifier = Modifier.size(16.dp),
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
private fun PlayerSheetOptionRow(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) DarkPcColors.accentSoft else DarkPcColors.surfaceRaised)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = label,
            color = if (selected) DarkPcColors.accent else DarkPcColors.text,
            style = TabularNumStyle.copy(
                fontSize = 13.5.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            ),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (selected) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = "Selected",
                tint = DarkPcColors.accent,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun PlayerControlChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    compact: Boolean = false,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(if (compact) 8.dp else 10.dp))
            .background(if (selected) DarkPcColors.accentSoft else DarkPcColors.surfaceRaised)
            .border(
                width = 0.5.dp,
                color = if (selected) DarkPcColors.accent.copy(alpha = 0.55f) else DarkPcColors.hairline,
                shape = RoundedCornerShape(if (compact) 8.dp else 10.dp),
            )
            .clickable(onClick = onClick)
            .padding(
                horizontal = if (compact) 8.dp else 12.dp,
                vertical = if (compact) 5.dp else 8.dp,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (selected) DarkPcColors.accent else DarkPcColors.text,
            style = TabularNumStyle.copy(
                fontSize = if (compact) 11.5.sp else 12.5.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            ),
            maxLines = 1,
        )
    }
}

@Composable
private fun PlayerMiniStepChip(
    label: String,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(DarkPcColors.surface)
            .border(0.5.dp, DarkPcColors.hairline, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = DarkPcColors.text,
            style = TabularNumStyle.copy(
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
            ),
            maxLines = 1,
        )
    }
}

@Composable
private fun WatchSubtitleOverlay(
    exoPlayer: ExoPlayer,
    overlayCuesFlow: StateFlow<List<ParsedSubtitleCue>>,
    playbackTickFlow: StateFlow<PlaybackTick>,
    isPlaying: Boolean,
    offsetMs: Long,
    fontSizePreset: String,
    bgOpacity: Int,
    controlsVisible: Boolean,
    isInPip: Boolean,
    modifier: Modifier = Modifier,
) {
    val cues by overlayCuesFlow.collectAsStateWithLifecycle()
    val tick by playbackTickFlow.collectAsStateWithLifecycle()
    var livePosMs by remember { mutableLongStateOf(tick.positionMs) }
    var boundarySyncVersion by remember { mutableIntStateOf(0) }

    // Wake subtitle scheduler immediately on seeks or playback speed changes
    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                livePosMs = exoPlayer.currentPosition.coerceAtLeast(0L)
                boundarySyncVersion++
            }

            override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
                boundarySyncVersion++
            }
        }
        exoPlayer.addListener(listener)
        onDispose { exoPlayer.removeListener(listener) }
    }

    // Keep position synced immediately on pause/seek/scrub ticks
    LaunchedEffect(tick.positionMs) {
        livePosMs = tick.positionMs
    }

    // Exact next-cue-boundary scheduling (~40-50x fewer wakeups than 60ms polling):
    // sleeps directly until the next cue startMs/endMs, woken immediately on seek/rate/offset/pause.
    LaunchedEffect(exoPlayer, isPlaying, cues, offsetMs, boundarySyncVersion) {
        if (cues.isEmpty()) return@LaunchedEffect
        livePosMs = exoPlayer.currentPosition.coerceAtLeast(0L)
        while (isPlaying) {
            val speed = exoPlayer.playbackParameters.speed
            val waitMs = WebVttCueEngine.delayUntilNextBoundaryMs(
                cues = cues,
                positionMs = livePosMs,
                offsetMs = offsetMs,
                playbackSpeed = speed,
                maxDelayMs = 5_000L,
            )
            delay(waitMs)
            livePosMs = exoPlayer.currentPosition.coerceAtLeast(0L)
        }
    }

    val activeCues = remember(cues, livePosMs, offsetMs) {
        WebVttCueEngine.findActiveCues(
            cues = cues,
            positionMs = livePosMs,
            offsetMs = offsetMs,
        )
    }
    if (activeCues.isEmpty()) return

    val baseSp = when (fontSizePreset.trim().lowercase(java.util.Locale.US)) {
        "small" -> 15f
        "large" -> 24f
        "xl" -> 30f
        else -> 19f
    }
    val effectiveSp = if (isInPip) (baseSp * 0.58f).coerceAtLeast(9f) else baseSp
    val bottomPadding by animateDpAsState(
        targetValue = when {
            isInPip -> 8.dp
            controlsVisible -> 92.dp
            else -> 28.dp
        },
        animationSpec = tween(durationMillis = 160),
        label = "subtitle_overlay_bottom_pad",
    )
    val bgAlpha = (bgOpacity.coerceIn(0, 255) / 255f)
    val bgColor = if (bgAlpha > 0.01f) Color.Black.copy(alpha = bgAlpha) else Color.Transparent

    Column(
        modifier = modifier
            .padding(
                start = if (isInPip) 8.dp else 24.dp,
                end = if (isInPip) 8.dp else 24.dp,
                bottom = bottomPadding,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(if (isInPip) 2.dp else 4.dp),
    ) {
        activeCues.forEach { cue ->
            cue.lines.forEach { line ->
                Box(
                    modifier = Modifier
                        .widthIn(max = 780.dp)
                        .clip(RoundedCornerShape(if (isInPip) 4.dp else 6.dp))
                        .background(bgColor)
                        .padding(
                            horizontal = if (isInPip) 5.dp else 10.dp,
                            vertical = if (isInPip) 1.dp else 3.dp,
                        ),
                ) {
                    Text(
                        text = line,
                        color = Color.White,
                        textAlign = TextAlign.Center,
                        style = TextStyle(
                            fontSize = effectiveSp.sp,
                            lineHeight = (effectiveSp * 1.28f).sp,
                            fontWeight = FontWeight.Medium,
                            shadow = Shadow(
                                color = Color.Black,
                                offset = Offset(1.5f, 2f),
                                blurRadius = 4f,
                            ),
                        ),
                    )
                }
            }
        }
    }
}
