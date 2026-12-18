package com.neekhar.pccontrol.feature.chat

import android.view.View
import androidx.annotation.OptIn
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.RepeatOne
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil3.compose.AsyncImage
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.neekhar.pccontrol.PcControlApp
import com.neekhar.pccontrol.core.network.PcApiClient
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.TabularNumStyle
import com.neekhar.pccontrol.core.ui.pcPointerHand

/**
 * Inline chat video card: poster frame at the video's aspect ratio (capped for tall Reels),
 * a centered play button, a duration badge and a quick Save button. Tapping opens the
 * fullscreen player hosted by ChatScreen via [ChatFileController.playVideo].
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ChatVideoCard(
    video: ChatAttachment,
    surfaceBg: Color,
    resolveAttachmentSource: (String) -> ChatAttachmentSource,
    onLongPress: (() -> Unit)?,
) {
    val colors = LocalPcColors.current
    val context = LocalContext.current
    val controller = LocalChatFileController.current
    val busy = controller?.isBusy(video) == true
    val (cardW, cardH) = remember(video.width, video.height) {
        ChatFileFormat.videoCardSize(video.width, video.height)
    }
    val duration = remember(video.durationMs) { ChatFileFormat.formatDuration(video.durationMs) }
    val posterRequest = remember(video.posterUrl) {
        val url = video.posterUrl?.takeIf { it.isNotBlank() } ?: return@remember null
        val src = resolveAttachmentSource(url)
        ImageRequest.Builder(context)
            .data(src.uri)
            .apply {
                if (src.headers.isNotEmpty()) {
                    val h = NetworkHeaders.Builder().apply {
                        src.headers.forEach { (k, v) -> set(k, v) }
                    }.build()
                    httpHeaders(h)
                }
            }
            .crossfade(true)
            .build()
    }
    var posterFailed by remember(video.posterUrl) { mutableStateOf(false) }
    val shape = RoundedCornerShape(12.dp)

    Box(
        modifier = Modifier
            .size(width = cardW.dp, height = cardH.dp)
            .clip(shape)
            .background(surfaceBg)
            .border(0.5.dp, colors.hairline, shape)
            .pcPointerHand()
            .combinedClickable(
                onClickLabel = "Play ${video.name}",
                onClick = { controller?.playVideo(video) },
                onLongClick = onLongPress,
            ),
    ) {
        if (posterRequest != null && !posterFailed) {
            AsyncImage(
                model = posterRequest,
                contentDescription = video.name,
                contentScale = ContentScale.Crop,
                onError = { posterFailed = true },
                modifier = Modifier.fillMaxSize(),
            )
        }

        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .align(Alignment.Center)
                .size(52.dp)
                .clip(CircleShape)
                .background(colors.mediaChip)
                .border(0.5.dp, colors.mediaChipBorder, CircleShape),
        ) {
            Icon(
                imageVector = Icons.Rounded.PlayArrow,
                contentDescription = null,
                tint = colors.onMedia,
                modifier = Modifier.size(30.dp),
            )
        }

        if (duration.isNotEmpty()) {
            Text(
                text = duration,
                style = TabularNumStyle,
                color = colors.onMedia,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(8.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(colors.mediaChip)
                    .padding(horizontal = 7.dp, vertical = 2.dp),
            )
        }

        if (controller != null) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(colors.mediaChip)
                    .pcPointerHand()
                    .clickable(
                        enabled = !busy,
                        onClickLabel = "Save to gallery",
                        onClick = { controller.saveVideoToGallery(video) },
                    ),
            ) {
                if (busy) {
                    CircularProgressIndicator(
                        color = colors.onMedia,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(16.dp),
                    )
                } else {
                    Icon(
                        imageVector = Icons.Rounded.Download,
                        contentDescription = "Save to gallery",
                        tint = colors.onMedia,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

/**
 * Fullscreen Media3 player for a chat video. Streams over the shared OkHttp client with the
 * same auth headers as other attachments (the server answers `Range` with 206, so seeking
 * doesn't download the whole file). The player pauses on `ON_STOP` and is released when the
 * dialog leaves composition, so audio never keeps playing in the background.
 */
@OptIn(UnstableApi::class)
@Composable
fun ChatVideoPlayerDialog(
    video: ChatAttachment,
    source: ChatAttachmentSource,
    controller: ChatFileController,
    onDismiss: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var muted by remember(video.id) { mutableStateOf(false) }
    var looping by remember(video.id) { mutableStateOf(false) }
    var failed by remember(video.id) { mutableStateOf(false) }
    var barsVisible by remember(video.id) { mutableStateOf(true) }
    val busy = controller.isBusy(video)

    val player = remember(source) {
        val dataSourceFactory = OkHttpDataSource.Factory(PcControlApp.instance.apiClient.mediaStreamingClient())
            .setUserAgent(PcApiClient.USER_AGENT)
            .setDefaultRequestProperties(source.headers)
        ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            .build()
            .apply {
                setMediaItem(MediaItem.fromUri(source.uri))
                playWhenReady = true
                prepare()
            }
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                failed = true
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) failed = false
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }

    DisposableEffect(lifecycleOwner, player) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) player.pause()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(player, muted) { player.volume = if (muted) 0f else 1f }
    LaunchedEffect(player, looping) {
        player.repeatMode = if (looping) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.media),
        ) {
            AndroidView(
                modifier = Modifier
                    .fillMaxSize()
                    .navigationBarsPadding(),
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        this.player = player
                        useController = true
                        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                        keepScreenOn = true
                        controllerShowTimeoutMs = 2500
                        setShutterBackgroundColor(android.graphics.Color.BLACK)
                        setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                        setShowNextButton(false)
                        setShowPreviousButton(false)
                        setShowShuffleButton(false)
                        setShowSubtitleButton(false)
                        setShowVrButton(false)
                        setControllerVisibilityListener(
                            PlayerView.ControllerVisibilityListener { visibility ->
                                barsVisible = visibility == View.VISIBLE
                            }
                        )
                    }
                },
                update = { view ->
                    if (view.player !== player) view.player = player
                },
                onRelease = { view -> view.player = null },
            )

            if (failed) {
                Text(
                    text = "Couldn't play video",
                    color = colors.onMedia,
                    style = type.body.copy(fontWeight = FontWeight.Medium),
                    modifier = Modifier
                        .align(Alignment.Center)
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.mediaChip)
                        .border(0.5.dp, colors.mediaChipBorder, RoundedCornerShape(12.dp))
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                )
            }

            if (barsVisible || failed) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .background(colors.overlay)
                        .statusBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                ) {
                    Text(
                        text = video.name.ifBlank { "Video" },
                        color = colors.onMedia,
                        style = type.cardTitle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(4.dp))
                    PlayerBarButton(
                        icon = if (muted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
                        label = if (muted) "Unmute" else "Mute",
                        onClick = { muted = !muted },
                    )
                    PlayerBarButton(
                        icon = if (looping) Icons.Rounded.RepeatOne else Icons.Rounded.Repeat,
                        label = if (looping) "Loop on" else "Loop off",
                        tint = if (looping) colors.accent else colors.onMedia,
                        onClick = { looping = !looping },
                    )
                    PlayerBarButton(
                        icon = Icons.Rounded.Share,
                        label = "Share",
                        enabled = !busy,
                        onClick = { controller.shareFile(video) },
                    )
                    PlayerBarButton(
                        icon = Icons.Rounded.Download,
                        label = "Save to gallery",
                        enabled = !busy,
                        busy = busy,
                        onClick = { controller.saveVideoToGallery(video) },
                    )
                    PlayerBarButton(
                        icon = Icons.Rounded.Close,
                        label = "Close video",
                        onClick = onDismiss,
                    )
                }
            }
        }
    }
}

@Composable
private fun PlayerBarButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    tint: Color = LocalPcColors.current.onMedia,
    enabled: Boolean = true,
    busy: Boolean = false,
) {
    val colors = LocalPcColors.current
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(36.dp)
            .clip(CircleShape)
            .background(colors.mediaChip)
            .border(0.5.dp, colors.mediaChipBorder, CircleShape)
            .clickable(enabled = enabled, onClickLabel = label, onClick = onClick),
    ) {
        if (busy) {
            CircularProgressIndicator(
                color = colors.onMedia,
                strokeWidth = 2.dp,
                modifier = Modifier.size(16.dp),
            )
        } else {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = if (enabled) tint else colors.onMediaDim,
                modifier = Modifier.size(19.dp),
            )
        }
    }
}
