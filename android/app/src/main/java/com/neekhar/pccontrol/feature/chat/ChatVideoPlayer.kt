package com.neekhar.pccontrol.feature.chat

import android.net.Uri
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.webkit.MimeTypeMap
import androidx.annotation.OptIn
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.RepeatOne
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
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
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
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
import com.neekhar.pccontrol.R
import com.neekhar.pccontrol.core.network.PcApiClient
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.TabularNumStyle
import com.neekhar.pccontrol.core.ui.pcPointerHand
import okhttp3.CacheControl
import java.net.SocketTimeoutException
import java.net.UnknownHostException

private const val TAG = "ChatVideoPlayer"

/**
 * Inline chat video card: poster frame at the video's aspect ratio (capped for tall Reels),
 * a centered play button, a duration badge, and a quick Save button with determinate/indeterminate
 * progress UI. Tapping opens the fullscreen player hosted by ChatScreen via
 * [ChatFileController.playVideo].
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
    val downloadProgress = controller?.progressOf(video)
    val busy = downloadProgress != null
    val (cardW, cardH) = remember(video.width, video.height) {
        ChatFileFormat.videoCardSize(video.width, video.height)
    }
    val duration = remember(video.durationMs) { ChatFileFormat.formatDuration(video.durationMs) }
    val posterSource = video.posterUrl?.takeIf { it.isNotBlank() }?.let(resolveAttachmentSource)
    val posterRequest = remember(posterSource) {
        val src = posterSource ?: return@remember null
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
    var posterFailed by remember(posterSource?.uri) { mutableStateOf(false) }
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
        } else if (video.name.isNotBlank()) {
            Text(
                text = video.name,
                color = colors.textDim,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 8.dp, end = 56.dp, bottom = 10.dp),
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
                    .padding(end = 8.dp, bottom = if (busy) 10.dp else 8.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(colors.mediaChip)
                    .padding(horizontal = 7.dp, vertical = 2.dp),
            )
        }

        if (controller != null) {
            if (downloadProgress != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .height(34.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(colors.mediaChip)
                        .border(0.5.dp, colors.mediaChipBorder, RoundedCornerShape(999.dp))
                        .padding(horizontal = 10.dp),
                ) {
                    val frac = downloadProgress.fraction
                    if (frac != null) {
                        CircularProgressIndicator(
                            progress = { frac.coerceIn(0.04f, 1f) },
                            color = colors.accent,
                            trackColor = colors.meterTrack,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(15.dp),
                        )
                    } else {
                        CircularProgressIndicator(
                            color = colors.accent,
                            trackColor = colors.meterTrack,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                    Text(
                        text = downloadProgress.compactLabel(),
                        style = TabularNumStyle,
                        color = colors.onMedia,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                    )
                }
            } else {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(colors.mediaChip)
                        .border(0.5.dp, colors.mediaChipBorder, CircleShape)
                        .pcPointerHand()
                        .clickable(
                            enabled = true,
                            onClickLabel = "Save to gallery",
                            onClick = { controller.saveVideoToGallery(video) },
                        ),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Download,
                        contentDescription = "Save to gallery",
                        tint = colors.onMedia,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }

        if (downloadProgress != null) {
            val frac = downloadProgress.fraction
            if (frac != null) {
                LinearProgressIndicator(
                    progress = { frac },
                    color = colors.accent,
                    trackColor = colors.meterTrack,
                    strokeCap = StrokeCap.Butt,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(3.dp),
                )
            } else {
                LinearProgressIndicator(
                    color = colors.accent,
                    trackColor = colors.meterTrack,
                    strokeCap = StrokeCap.Butt,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(3.dp),
                )
            }
        }
    }
}

/**
 * Fullscreen Media3 player for a chat video.
 *
 * - Plays immediately from disk if a valid cached copy exists, otherwise streams online via
 *   [PcApiClient.mediaStreamingClient] (cache-disabled OkHttp with `Range` / `206` support and
 *   scoped auth headers).
 * - Uses a `TextureView`-backed [PlayerView] inside Compose [Dialog] so video frames composite
 *   cleanly without `SurfaceView` z-order glitches, and enables MediaCodec decoder fallback.
 * - Automatically fails over from Tailscale to Cloudflare public API on transport errors.
 * - Pauses on `ON_STOP` and releases when dismissed.
 */
@OptIn(UnstableApi::class)
@Composable
fun ChatVideoPlayerDialog(
    video: ChatAttachment,
    source: ChatAttachmentSource,
    resolveSource: (String) -> ChatAttachmentSource,
    resolveCloudflareFallback: (String) -> ChatAttachmentSource?,
    onReportTailscaleFailure: () -> Unit,
    controller: ChatFileController,
    onDismiss: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var muted by remember(video.id) { mutableStateOf(false) }
    var looping by remember(video.id) { mutableStateOf(false) }
    var activeSource by remember(video.id) { mutableStateOf(source) }
    var retryNonce by remember(video.id) { mutableIntStateOf(0) }
    var triedCloudflareFallback by remember(video.id) { mutableStateOf(false) }
    var resumePositionMs by remember(video.id) { mutableLongStateOf(0L) }
    var errorMessage by remember(video.id) { mutableStateOf<String?>(null) }
    var isBuffering by remember(video.id) { mutableStateOf(true) }
    var hasRenderedFirstFrame by remember(video.id) { mutableStateOf(false) }
    var barsVisible by remember(video.id) { mutableStateOf(true) }

    val downloadProgress = controller.progressOf(video)
    val busy = downloadProgress != null
    val cachedLocalFile = remember(video.id, retryNonce) { controller.cachedFileIfValid(video) }

    val player = remember(video.id, activeSource, cachedLocalFile?.absolutePath, retryNonce) {
        val httpFactory = OkHttpDataSource.Factory(PcControlApp.instance.apiClient.mediaStreamingClient())
            .setUserAgent(PcApiClient.USER_AGENT)
            .setCacheControl(CacheControl.FORCE_NETWORK)
            .setDefaultRequestProperties(activeSource.headers)
        val dataSourceFactory = DefaultDataSource.Factory(context, httpFactory)
        val renderersFactory = DefaultRenderersFactory(context)
            .setEnableDecoderFallback(true)
        ExoPlayer.Builder(context, renderersFactory)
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
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                Log.w(TAG, "Playback error for ${video.id} uri=${activeSource.uri} code=${error.errorCodeName}", error)
                if (cachedLocalFile == null && !triedCloudflareFallback && isNetworkPlaybackError(error)) {
                    val cfFallback = resolveCloudflareFallback(video.url)
                    if (cfFallback != null && cfFallback.uri != activeSource.uri) {
                        onReportTailscaleFailure()
                        resumePositionMs = player.currentPosition.coerceAtLeast(0L)
                        triedCloudflareFallback = true
                        errorMessage = null
                        isBuffering = true
                        activeSource = cfFallback
                        return
                    }
                }
                isBuffering = false
                errorMessage = formatPlaybackError(error)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        if (errorMessage == null) isBuffering = true
                    }
                    Player.STATE_READY -> {
                        errorMessage = null
                        isBuffering = false
                    }
                    Player.STATE_ENDED -> {
                        isBuffering = false
                    }
                    else -> Unit
                }
            }

            override fun onRenderedFirstFrame() {
                hasRenderedFirstFrame = true
                isBuffering = false
                errorMessage = null
            }
        }
        player.addListener(listener)

        val mediaUri = if (cachedLocalFile != null) {
            Uri.fromFile(cachedLocalFile)
        } else {
            Uri.parse(activeSource.uri)
        }
        val videoMime = ChatFileFormat.resolveViewMime(video.mimeType, video.name) { ext ->
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
        }.takeIf { it.startsWith("video/") }
        val mediaItem = MediaItem.Builder()
            .setUri(mediaUri)
            .apply { if (videoMime != null) setMimeType(videoMime) }
            .build()

        player.volume = if (muted) 0f else 1f
        player.repeatMode = if (looping) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        if (resumePositionMs > 0L) {
            player.setMediaItem(mediaItem, resumePositionMs)
        } else {
            player.setMediaItem(mediaItem)
        }
        player.playWhenReady = true
        player.prepare()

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
                    (LayoutInflater.from(ctx).inflate(R.layout.view_chat_player, null, false) as PlayerView).apply {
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
                            },
                        )
                    }
                },
                update = { view ->
                    if (view.player !== player) view.player = player
                },
                onRelease = { view -> view.player = null },
            )

            if (isBuffering && !hasRenderedFirstFrame && errorMessage == null) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(56.dp)
                        .clip(CircleShape)
                        .background(colors.mediaChip)
                        .border(0.5.dp, colors.mediaChipBorder, CircleShape),
                ) {
                    CircularProgressIndicator(
                        color = colors.accent,
                        trackColor = colors.meterTrack,
                        strokeWidth = 2.5.dp,
                        modifier = Modifier.size(26.dp),
                    )
                }
            }

            errorMessage?.let { errDetail ->
                Column(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(horizontal = 24.dp)
                        .widthIn(min = 240.dp, max = 340.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(colors.surface)
                        .border(0.5.dp, colors.hairline, RoundedCornerShape(16.dp))
                        .padding(16.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Warning,
                            contentDescription = null,
                            tint = colors.bad,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = "Couldn't play video",
                            color = colors.text,
                            style = type.cardTitle,
                        )
                    }
                    Text(
                        text = errDetail,
                        color = colors.textDim,
                        style = type.caption,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                            modifier = Modifier
                                .weight(1f)
                                .height(40.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(colors.accent)
                                .pcPointerHand()
                                .clickable {
                                    resumePositionMs = player.currentPosition.coerceAtLeast(0L)
                                    errorMessage = null
                                    triedCloudflareFallback = false
                                    hasRenderedFirstFrame = false
                                    isBuffering = true
                                    activeSource = resolveSource(video.url)
                                    retryNonce += 1
                                }
                                .padding(horizontal = 12.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = null,
                                tint = colors.onAccent,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = "Retry",
                                color = colors.onAccent,
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                            modifier = Modifier
                                .weight(1f)
                                .height(40.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(colors.surfaceRaised)
                                .pcPointerHand()
                                .clickable(enabled = !busy) {
                                    controller.open(video)
                                }
                                .padding(horizontal = 12.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.OpenInNew,
                                contentDescription = null,
                                tint = colors.text,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = "Open",
                                color = colors.text,
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }
            }

            if (barsVisible || errorMessage != null || downloadProgress != null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .background(colors.overlay)
                        .statusBarsPadding(),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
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
                        if (downloadProgress != null) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier
                                    .height(36.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(colors.mediaChip)
                                    .border(0.5.dp, colors.mediaChipBorder, RoundedCornerShape(999.dp))
                                    .padding(horizontal = 10.dp),
                            ) {
                                val frac = downloadProgress.fraction
                                if (frac != null) {
                                    CircularProgressIndicator(
                                        progress = { frac.coerceIn(0.04f, 1f) },
                                        color = colors.accent,
                                        trackColor = colors.meterTrack,
                                        strokeWidth = 2.dp,
                                        modifier = Modifier.size(15.dp),
                                    )
                                } else {
                                    CircularProgressIndicator(
                                        color = colors.accent,
                                        trackColor = colors.meterTrack,
                                        strokeWidth = 2.dp,
                                        modifier = Modifier.size(15.dp),
                                    )
                                }
                                Text(
                                    text = downloadProgress.compactLabel(),
                                    style = TabularNumStyle,
                                    color = colors.onMedia,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                )
                            }
                        } else {
                            PlayerBarButton(
                                icon = Icons.Rounded.Download,
                                label = "Save to gallery",
                                enabled = true,
                                onClick = { controller.saveVideoToGallery(video) },
                            )
                        }
                        PlayerBarButton(
                            icon = Icons.Rounded.Close,
                            label = "Close video",
                            onClick = onDismiss,
                        )
                    }
                    if (downloadProgress != null) {
                        val frac = downloadProgress.fraction
                        if (frac != null) {
                            LinearProgressIndicator(
                                progress = { frac },
                                color = colors.accent,
                                trackColor = colors.meterTrack,
                                strokeCap = StrokeCap.Butt,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(2.5.dp),
                            )
                        } else {
                            LinearProgressIndicator(
                                color = colors.accent,
                                trackColor = colors.meterTrack,
                                strokeCap = StrokeCap.Butt,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(2.5.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(UnstableApi::class)
private fun isNetworkPlaybackError(error: PlaybackException): Boolean {
    if (error.cause is HttpDataSource.HttpDataSourceException) return true
    return error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
        error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
        error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ||
        error.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED
}

@OptIn(UnstableApi::class)
private fun formatPlaybackError(error: PlaybackException): String {
    val cause = error.cause
    if (cause is HttpDataSource.InvalidResponseCodeException) {
        return when (cause.responseCode) {
            401, 403 -> "Authentication rejected (HTTP ${cause.responseCode})"
            404 -> "Video file no longer exists on server (HTTP 404)"
            else -> "Server returned HTTP ${cause.responseCode}"
        }
    }
    if (cause is HttpDataSource.HttpDataSourceException) {
        val inner = cause.cause
        return when (inner) {
            is SocketTimeoutException -> "Connection timed out while streaming"
            is UnknownHostException -> "Server unreachable — check network connection"
            else -> "Network error while streaming"
        }
    }
    return when (error.errorCode) {
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        -> "Unsupported video codec on this device"
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        -> "Unsupported or corrupted video container"
        else -> error.localizedMessage?.takeIf { it.isNotBlank() } ?: error.errorCodeName
    }
}

@Composable
private fun PlayerBarButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    tint: Color = LocalPcColors.current.onMedia,
    enabled: Boolean = true,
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
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = if (enabled) tint else colors.onMediaDim,
            modifier = Modifier.size(19.dp),
        )
    }
}
