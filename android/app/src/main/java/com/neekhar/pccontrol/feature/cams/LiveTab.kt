package com.neekhar.pccontrol.feature.cams

import android.view.HapticFeedbackConstants
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ControlCamera
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.Hd
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.MonoTextStyle
import com.neekhar.pccontrol.core.theme.PcDimens
import com.neekhar.pccontrol.core.ui.LocalPcWindowInfo
import com.neekhar.pccontrol.core.ui.PcStatusDot
import com.neekhar.pccontrol.core.ui.PcAnimatedVisibility
import com.neekhar.pccontrol.core.ui.PcCard
import com.neekhar.pccontrol.core.ui.PcDesktopTwoColumnRow
import com.neekhar.pccontrol.core.ui.PcMotion
import com.neekhar.pccontrol.core.ui.PcSectionLabel
import com.neekhar.pccontrol.core.ui.pcPressScale
import com.neekhar.pccontrol.core.ui.rememberAdaptiveHorizontalPadding
import com.neekhar.pccontrol.core.ui.rememberReducedMotion
import org.webrtc.VideoTrack

data class LiveCamFeed(
    val camId: CamId,
    val state: LinkState,
    val videoTrack: VideoTrack?,
)

/**
 * Live tab: pure-Kotlin WebRTC camera wall (`cat`, `cat2`, `cat3`/`cat3hd`), hero + thumbnail strip
 * default layout with optional stacked grid, pinch-to-zoom video cards with instant JPEG frame
 * placeholders, fullscreen landscape, and native `cat3` PTZ control pad + saved presets.
 */
@Composable
fun LiveTab(
    feeds: Map<CamId, LiveCamFeed>,
    snapshotBaseUrl: String,
    heroCam: CamId,
    stackedLayout: Boolean,
    cat3Hd: Boolean,
    hardwareCaps: CamsHardwareCapabilities,
    camMicOn: Boolean,
    ptzOpen: Boolean,
    ptzPresets: List<PtzPreset>,
    activePresetId: String?,
    onSelectHero: (CamId) -> Unit,
    onToggleCat3Hd: () -> Unit,
    onToggleCamMic: () -> Unit,
    onTogglePtzOpen: () -> Unit,
    onPtzStart: (String) -> Unit,
    onPtzStop: () -> Unit,
    onRunPtzPreset: (PtzPreset) -> Unit,
    onEnterFullscreen: (CamId) -> Unit,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    val windowInfo = LocalPcWindowInfo.current
    val useDesktopConsole = windowInfo.isDesktopLayout
    val sidePad = if (useDesktopConsole) {
        rememberAdaptiveHorizontalPadding(maxWidth = 1360.dp, wideContent = true)
    } else {
        PcDimens.ScreenPad
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(PcDimens.Space3),
    ) {
        if (!stackedLayout) {
            val mainFeed = feeds[heroCam] ?: LiveCamFeed(heroCam, LinkState(), null)
            val others = CamsConfig.CAMS.filter { it != heroCam }
            if (useDesktopConsole) {
                // Desktop security console: Large Hero (68%) + stacked secondary feeds & PTZ sidebar (32%)
                Box(modifier = Modifier.padding(horizontal = sidePad)) {
                    PcDesktopTwoColumnRow(
                        useTwoColumns = true,
                        leftWeight = 2.15f,
                        rightWeight = 1f,
                        horizontalGap = 14.dp,
                        verticalGap = 12.dp,
                        left = {
                            LiveCamCard(
                                feed = mainFeed,
                                snapshotBaseUrl = snapshotBaseUrl,
                                focused = true,
                                fullscreen = false,
                                compact = false,
                                camMicOn = camMicOn,
                                cat3Hd = cat3Hd,
                                ptzOpen = ptzOpen,
                                onTapCard = {},
                                onFullscreen = { onEnterFullscreen(heroCam) },
                                onToggleCamMic = onToggleCamMic,
                                onToggleCat3Hd = onToggleCat3Hd,
                                onTogglePtz = onTogglePtzOpen,
                                onPtzStart = onPtzStart,
                                onPtzStop = onPtzStop,
                            )
                            StreamTelemetryLine(
                                state = mainFeed.state,
                                hdDecoder = if (heroCam == CamId.CAT3 && cat3Hd) hardwareCaps.h265?.name else null,
                            )
                        },
                        right = {
                            others.forEach { cam ->
                                val feed = feeds[cam] ?: LiveCamFeed(cam, LinkState(), null)
                                LiveCamCard(
                                    feed = feed,
                                    snapshotBaseUrl = snapshotBaseUrl,
                                    focused = false,
                                    fullscreen = false,
                                    compact = true,
                                    camMicOn = false,
                                    cat3Hd = cat3Hd,
                                    ptzOpen = false,
                                    onTapCard = {
                                        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                                        onSelectHero(cam)
                                    },
                                    onFullscreen = { onEnterFullscreen(cam) },
                                    onToggleCamMic = {},
                                    onToggleCat3Hd = {},
                                    onTogglePtz = {},
                                    onPtzStart = {},
                                    onPtzStop = {},
                                )
                            }
                            if (heroCam == CamId.CAT3) {
                                PtzPresetsSection(
                                    presets = ptzPresets,
                                    activePresetId = activePresetId,
                                    onRunPreset = onRunPtzPreset,
                                    onPtzStart = onPtzStart,
                                    onPtzStop = onPtzStop,
                                )
                            }
                        },
                    )
                }
            } else {
                // Default Hero + Thumbnail strip layout: 1 large 16:9 hero feed + compact horizontal strip below
                LiveCamCard(
                    feed = mainFeed,
                    snapshotBaseUrl = snapshotBaseUrl,
                    focused = true,
                    fullscreen = false,
                    compact = false,
                    camMicOn = camMicOn,
                    cat3Hd = cat3Hd,
                    ptzOpen = ptzOpen,
                    onTapCard = {},
                    onFullscreen = { onEnterFullscreen(heroCam) },
                    onToggleCamMic = onToggleCamMic,
                    onToggleCat3Hd = onToggleCat3Hd,
                    onTogglePtz = onTogglePtzOpen,
                    onPtzStart = onPtzStart,
                    onPtzStop = onPtzStop,
                    modifier = Modifier.padding(horizontal = PcDimens.ScreenPad),
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PcDimens.ScreenPad),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    others.forEach { cam ->
                        val feed = feeds[cam] ?: LiveCamFeed(cam, LinkState(), null)
                        LiveCamCard(
                            feed = feed,
                            snapshotBaseUrl = snapshotBaseUrl,
                            focused = false,
                            fullscreen = false,
                            compact = true,
                            camMicOn = false,
                            cat3Hd = cat3Hd,
                            ptzOpen = false,
                            onTapCard = {
                                view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                                onSelectHero(cam)
                            },
                            onFullscreen = {},
                            onToggleCamMic = {},
                            onToggleCat3Hd = {},
                            onTogglePtz = {},
                            onPtzStart = {},
                            onPtzStop = {},
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                StreamTelemetryLine(
                    state = mainFeed.state,
                    hdDecoder = if (heroCam == CamId.CAT3 && cat3Hd) hardwareCaps.h265?.name else null,
                    modifier = Modifier.padding(horizontal = PcDimens.ScreenPad),
                )

                if (heroCam == CamId.CAT3) {
                    PtzPresetsSection(
                        presets = ptzPresets,
                        activePresetId = activePresetId,
                        onRunPreset = onRunPtzPreset,
                        onPtzStart = onPtzStart,
                        onPtzStop = onPtzStop,
                    )
                }
            }
        } else {
            if (useDesktopConsole) {
                // Multi-cam desktop wall: 3-column side-by-side on wide monitors, 2-column on narrower desktop windows
                val wallCols = if (windowInfo.contentWidthDp >= 1060) 3 else 2
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = sidePad),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CamsConfig.CAMS.chunked(wallCols).forEach { rowCams ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            rowCams.forEach { cam ->
                                val feed = feeds[cam] ?: LiveCamFeed(cam, LinkState(), null)
                                LiveCamCard(
                                    feed = feed,
                                    snapshotBaseUrl = snapshotBaseUrl,
                                    focused = cam == heroCam,
                                    fullscreen = false,
                                    compact = false,
                                    camMicOn = camMicOn,
                                    cat3Hd = cat3Hd,
                                    ptzOpen = ptzOpen,
                                    onTapCard = { onSelectHero(cam) },
                                    onFullscreen = { onEnterFullscreen(cam) },
                                    onToggleCamMic = onToggleCamMic,
                                    onToggleCat3Hd = onToggleCat3Hd,
                                    onTogglePtz = onTogglePtzOpen,
                                    onPtzStart = onPtzStart,
                                    onPtzStop = onPtzStop,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            repeat(wallCols - rowCams.size) {
                                Spacer(modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
            } else {
                // Optional stacked full-width grid view
                CamsConfig.CAMS.forEach { cam ->
                    val feed = feeds[cam] ?: LiveCamFeed(cam, LinkState(), null)
                    LiveCamCard(
                        feed = feed,
                        snapshotBaseUrl = snapshotBaseUrl,
                        focused = false,
                        fullscreen = false,
                        compact = false,
                        camMicOn = camMicOn,
                        cat3Hd = cat3Hd,
                        ptzOpen = ptzOpen,
                        onTapCard = { onSelectHero(cam) },
                        onFullscreen = { onEnterFullscreen(cam) },
                        onToggleCamMic = onToggleCamMic,
                        onToggleCat3Hd = onToggleCat3Hd,
                        onTogglePtz = onTogglePtzOpen,
                        onPtzStart = onPtzStart,
                        onPtzStop = onPtzStop,
                        modifier = Modifier.padding(horizontal = PcDimens.ScreenPad),
                    )
                }
            }

            if (ptzOpen) {
                Box(modifier = Modifier.padding(horizontal = if (useDesktopConsole) sidePad - PcDimens.ScreenPad else 0.dp)) {
                    PtzPresetsSection(
                        presets = ptzPresets,
                        activePresetId = activePresetId,
                        onRunPreset = onRunPtzPreset,
                        onPtzStart = onPtzStart,
                        onPtzStop = onPtzStop,
                    )
                }
            }
        }
    }
}

/** Fullscreen landscape live camera view. */
@Composable
fun LiveFullscreenOverlay(
    feed: LiveCamFeed,
    snapshotBaseUrl: String,
    cat3Hd: Boolean,
    camMicOn: Boolean,
    ptzOpen: Boolean,
    onExitFullscreen: () -> Unit,
    onToggleCamMic: () -> Unit,
    onToggleCat3Hd: () -> Unit,
    onTogglePtz: () -> Unit,
    onPtzStart: (String) -> Unit,
    onPtzStop: () -> Unit,
) {
    val colors = LocalPcColors.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.media),
    ) {
        LiveCamCard(
            feed = feed,
            snapshotBaseUrl = snapshotBaseUrl,
            focused = true,
            fullscreen = true,
            compact = false,
            camMicOn = camMicOn,
            cat3Hd = cat3Hd,
            ptzOpen = ptzOpen,
            onTapCard = {},
            onFullscreen = onExitFullscreen,
            onToggleCamMic = onToggleCamMic,
            onToggleCat3Hd = onToggleCat3Hd,
            onTogglePtz = onTogglePtz,
            onPtzStart = onPtzStart,
            onPtzStop = onPtzStop,
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
        )
    }
}

@Composable
private fun LiveCamCard(
    feed: LiveCamFeed,
    snapshotBaseUrl: String,
    focused: Boolean,
    fullscreen: Boolean,
    compact: Boolean,
    camMicOn: Boolean,
    cat3Hd: Boolean,
    ptzOpen: Boolean,
    onTapCard: () -> Unit,
    onFullscreen: () -> Unit,
    onToggleCamMic: () -> Unit,
    onToggleCat3Hd: () -> Unit,
    onTogglePtz: () -> Unit,
    onPtzStart: (String) -> Unit,
    onPtzStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val context = LocalContext.current
    val reducedMotion = rememberReducedMotion()
    val state = feed.state
    var firstFrameRendered by remember(feed.camId, feed.videoTrack) { mutableStateOf(false) }
    var snapshotReady by remember(feed.camId, snapshotBaseUrl) { mutableStateOf(false) }
    val videoLive = feed.videoTrack != null && (firstFrameRendered || state.fps > 0)
    val showStatusCenter = !videoLive && (!snapshotReady || state.phase == LinkPhase.ERROR || state.phase == LinkPhase.RETRYING || state.phase == LinkPhase.STALLED)
    val placeholderAlpha by animateFloatAsState(
        targetValue = if (videoLive) 0f else 1f,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeStandard, reducedMotion),
        label = "liveCamPlaceholderAlpha",
    )
    val corner = when {
        fullscreen -> 0.dp
        compact -> PcDimens.RadiusSm
        else -> PcDimens.RadiusLg
    }

    val snapshotRequest = remember(snapshotBaseUrl, feed.camId) {
        val url = "${snapshotBaseUrl.trimEnd('/')}/api/frame.jpeg?src=${feed.camId.id}"
        ImageRequest.Builder(context)
            .data(url)
            .memoryCachePolicy(CachePolicy.DISABLED)
            .diskCachePolicy(CachePolicy.DISABLED)
            .build()
    }

    val cardModifier = if (fullscreen) {
        modifier
            .fillMaxSize()
            .background(colors.media)
    } else {
        val shape = RoundedCornerShape(corner)
        modifier
            .fillMaxWidth()
            .aspectRatio(16f / 9f)
            .clip(shape)
            .background(colors.media)
    }

    Box(modifier = cardModifier) {
        if (feed.videoTrack != null) {
            if (compact) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable(onClick = onTapCard),
                ) {
                    WebRtcLivePlayer(
                        videoTrack = feed.videoTrack,
                        zoomable = false,
                        onFirstFrameRendered = { firstFrameRendered = true },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            } else {
                PinchZoomBox(
                    enabled = true,
                    resetKey = "${feed.camId.id}:$fullscreen:$focused",
                    onTap = if (fullscreen || focused) null else onTapCard,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    WebRtcLivePlayer(
                        videoTrack = feed.videoTrack,
                        zoomable = true,
                        onFirstFrameRendered = { firstFrameRendered = true },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(enabled = !fullscreen, onClick = onTapCard),
            )
        }

        // Smooth crossfade from JPEG snapshot poster into live WebRTC video on connect
        if (placeholderAlpha > 0.01f && snapshotBaseUrl.isNotBlank()) {
            AsyncImage(
                model = snapshotRequest,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                onSuccess = { snapshotReady = true },
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = placeholderAlpha },
            )
        }

        // Center connecting / error state (fades smoothly out once snapshot or live frame is visible)
        PcAnimatedVisibility(
            visible = showStatusCenter && !compact,
            enter = fadeIn(animationSpec = tween(durationMillis = PcMotion.FadeFast, easing = PcMotion.EaseOut)),
            exit = fadeOut(animationSpec = tween(durationMillis = PcMotion.FadeFast, easing = PcMotion.EaseIn)),
            label = "liveCamStatusCenter",
            modifier = Modifier.align(Alignment.Center),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (state.phase == LinkPhase.ERROR) {
                    Icon(
                        imageVector = Icons.Rounded.VideocamOff,
                        contentDescription = null,
                        tint = colors.onMediaDim,
                        modifier = Modifier.size(28.dp),
                    )
                } else {
                    CircularProgressIndicator(
                        modifier = Modifier.size(24.dp),
                        strokeWidth = 2.5.dp,
                        color = colors.onMediaDim,
                    )
                }
                Text(
                    text = when (state.phase) {
                        LinkPhase.RETRYING -> "${state.error ?: "Disconnected"} · retrying in ${state.retryIn ?: 1}s"
                        LinkPhase.ERROR -> state.error ?: "Offline"
                        LinkPhase.STALLED -> "Stalled · waiting for frames…"
                        else -> if (state.attempt > 1) "Reconnecting…" else "Connecting…"
                    },
                    color = colors.onMediaDim,
                    style = type.caption,
                    textAlign = TextAlign.Center,
                )
            }
        }

        // Top-left camera label pill chip with subtle breathing red LIVE indicator dot
        Row(
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(if (compact) 6.dp else 10.dp)
                .clip(CircleShape)
                .background(colors.mediaChip)
                .padding(
                    horizontal = if (compact) 7.dp else 9.dp,
                    vertical = if (compact) 3.dp else 4.dp,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 6.dp),
        ) {
            val dotColor = when {
                videoLive -> colors.bad
                state.phase == LinkPhase.ERROR -> colors.bad
                else -> colors.warn
            }
            PcStatusDot(color = dotColor, size = 6.dp)
            if (videoLive && !compact) {
                Text(
                    text = "LIVE",
                    color = colors.onMedia,
                    style = type.micro.copy(
                        color = colors.onMedia,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 0.6.sp,
                    ),
                    maxLines = 1,
                )
                Text(
                    text = "·",
                    color = colors.onMediaDim,
                    style = type.micro.copy(color = colors.onMediaDim),
                    maxLines = 1,
                )
            }
            Text(
                text = feed.camId.displayName,
                color = colors.onMedia,
                style = if (compact) {
                    type.micro.copy(color = colors.onMedia, fontWeight = FontWeight.Medium)
                } else {
                    type.caption.copy(color = colors.onMedia, fontWeight = FontWeight.Medium)
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        // Top-right single borderless Fullscreen icon (no dark square backdrop)
        if (!compact) {
            BorderlessOverlayIconButton(
                icon = if (fullscreen) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
                contentDescription = if (fullscreen) "Exit fullscreen" else "Fullscreen",
                onClick = onFullscreen,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(4.dp),
            )
        }

        // cat3 bottom-left control chips (Cam mic, HD, PTZ) + bottom-right PTZ D-pad
        if (!compact && feed.camId == CamId.CAT3) {
            Row(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(if (fullscreen) 16.dp else 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OverlayToggleChip(
                    icon = if (camMicOn) Icons.AutoMirrored.Rounded.VolumeUp else Icons.AutoMirrored.Rounded.VolumeOff,
                    contentDescription = if (camMicOn) "Cam mic on" else "Cam mic off",
                    active = camMicOn,
                    onClick = onToggleCamMic,
                )
                OverlayToggleChip(
                    icon = Icons.Rounded.Hd,
                    contentDescription = if (cat3Hd) "HD on" else "HD off",
                    active = cat3Hd,
                    onClick = onToggleCat3Hd,
                )
                OverlayToggleChip(
                    icon = Icons.Rounded.ControlCamera,
                    contentDescription = "Pan / tilt",
                    active = ptzOpen,
                    onClick = onTogglePtz,
                )
            }

            PcAnimatedVisibility(
                visible = ptzOpen,
                enter = fadeIn(tween(durationMillis = PcMotion.FadeFast, easing = PcMotion.EaseOut)) +
                    scaleIn(initialScale = 0.94f, animationSpec = PcMotion.SpringSnappy),
                exit = fadeOut(tween(durationMillis = PcMotion.FadeFast, easing = PcMotion.EaseIn)) +
                    scaleOut(targetScale = 0.94f, animationSpec = PcMotion.SpringSnappy),
                label = "ptzPadVisibility",
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(if (fullscreen) 20.dp else 10.dp),
            ) {
                PtzControlPad(
                    size = if (fullscreen) 172.dp else 142.dp,
                    onStart = onPtzStart,
                    onStop = onPtzStop,
                    onClose = onTogglePtz,
                )
            }
        }
    }
}

@Composable
private fun BorderlessOverlayIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .size(40.dp)
            .pcPressScale(interactionSource = interactionSource, pressedScale = 0.94f)
            .clip(CircleShape)
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(),
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = colors.media.copy(alpha = 0.55f),
            modifier = Modifier
                .offset(x = 0.5.dp, y = 1.dp)
                .size(22.dp),
        )
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = colors.onMedia,
            modifier = Modifier.size(22.dp),
        )
    }
}

@Composable
private fun OverlayToggleChip(
    icon: ImageVector,
    contentDescription: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalPcColors.current
    val reducedMotion = rememberReducedMotion()
    val interactionSource = remember { MutableInteractionSource() }
    val chipBg by animateColorAsState(
        targetValue = if (active) colors.accent else colors.mediaChip,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
        label = "overlayChipBg",
    )
    val chipBorder by animateColorAsState(
        targetValue = if (active) colors.accent else colors.mediaChipBorder,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
        label = "overlayChipBorder",
    )
    val chipTint by animateColorAsState(
        targetValue = if (active) colors.onAccent else colors.onMedia,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
        label = "overlayChipTint",
    )
    Box(
        modifier = Modifier
            .size(40.dp)
            .pcPressScale(interactionSource = interactionSource, pressedScale = 0.94f)
            .clip(CircleShape)
            .background(chipBg)
            .border(
                width = 0.5.dp,
                color = chipBorder,
                shape = CircleShape,
            )
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(),
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = chipTint,
            modifier = Modifier.size(20.dp),
        )
    }
}

/**
 * Press-and-hold directional PTZ pad for `cat3` (`cam-ptz`).
 * Sends `/ptz/move?dir=...` on pointer down and immediately sends `/ptz/stop` on pointer release/cancel.
 */
@Composable
fun PtzControlPad(
    size: Dp,
    onStart: (String) -> Unit,
    onStop: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val view = LocalView.current
    var activeDir by remember { mutableStateOf<String?>(null) }
    val cell = size / 3f

    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(colors.mediaChip)
            .border(0.5.dp, colors.mediaChipBorder, CircleShape),
    ) {
        PtzDirButton(
            dir = "up",
            icon = Icons.Rounded.KeyboardArrowUp,
            cellSize = cell,
            active = activeDir == "up",
            onPress = {
                view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                activeDir = "up"
                onStart("up")
            },
            onRelease = {
                activeDir = null
                onStop()
            },
            modifier = Modifier.align(Alignment.TopCenter),
        )
        PtzDirButton(
            dir = "down",
            icon = Icons.Rounded.KeyboardArrowDown,
            cellSize = cell,
            active = activeDir == "down",
            onPress = {
                view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                activeDir = "down"
                onStart("down")
            },
            onRelease = {
                activeDir = null
                onStop()
            },
            modifier = Modifier.align(Alignment.BottomCenter),
        )
        PtzDirButton(
            dir = "left",
            icon = Icons.Rounded.KeyboardArrowLeft,
            cellSize = cell,
            active = activeDir == "left",
            onPress = {
                view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                activeDir = "left"
                onStart("left")
            },
            onRelease = {
                activeDir = null
                onStop()
            },
            modifier = Modifier.align(Alignment.CenterStart),
        )
        PtzDirButton(
            dir = "right",
            icon = Icons.Rounded.KeyboardArrowRight,
            cellSize = cell,
            active = activeDir == "right",
            onPress = {
                view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                activeDir = "right"
                onStart("right")
            },
            onRelease = {
                activeDir = null
                onStop()
            },
            modifier = Modifier.align(Alignment.CenterEnd),
        )

        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .size(cell * 0.78f)
                .clip(CircleShape)
                .background(colors.ripple)
                .clickable(onClick = onClose),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = "Close pan / tilt",
                tint = colors.onMedia,
                modifier = Modifier.size(cell * 0.4f),
            )
        }
    }
}

@Composable
private fun PtzDirButton(
    dir: String,
    icon: ImageVector,
    cellSize: Dp,
    active: Boolean,
    onPress: () -> Unit,
    onRelease: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    Box(
        modifier = modifier
            .size(cellSize)
            .clip(CircleShape)
            .background(if (active) colors.accent else colors.mediaChip.copy(alpha = 0f))
            .pointerInput(dir) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    onPress()
                    waitForUpOrCancellation()
                    onRelease()
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = "Move $dir",
            tint = if (active) colors.onAccent else colors.onMedia,
            modifier = Modifier.size(cellSize * 0.62f),
        )
    }
}

@Composable
private fun PtzPresetsSection(
    presets: List<PtzPreset>,
    activePresetId: String?,
    onRunPreset: (PtzPreset) -> Unit,
    onPtzStart: (String) -> Unit,
    onPtzStop: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    Column(verticalArrangement = Arrangement.spacedBy(PcDimens.Space2)) {
        PcSectionLabel(
            label = "Food bowl PTZ presets",
            icon = Icons.Rounded.ControlCamera,
            modifier = Modifier.padding(horizontal = PcDimens.ScreenPad),
        )
        LazyRow(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = PcDimens.ScreenPad),
            horizontalArrangement = Arrangement.spacedBy(PcDimens.Space2),
        ) {
            items(presets, key = { it.id }) { preset ->
                val busy = activePresetId == preset.id
                val reducedMotion = rememberReducedMotion()
                val interactionSource = remember { MutableInteractionSource() }
                val presetBg by animateColorAsState(
                    targetValue = if (busy) colors.accentSoft else colors.surface,
                    animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                    label = "ptzPresetBg_${preset.id}",
                )
                val presetFg by animateColorAsState(
                    targetValue = if (busy) colors.accent else colors.text,
                    animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                    label = "ptzPresetFg_${preset.id}",
                )
                Row(
                    modifier = Modifier
                        .height(38.dp)
                        .pcPressScale(
                            interactionSource = interactionSource,
                            pressedScale = 0.96f,
                            enabled = activePresetId == null,
                        )
                        .clip(CircleShape)
                        .background(presetBg)
                        .clickable(
                            enabled = activePresetId == null,
                            interactionSource = interactionSource,
                            indication = ripple(),
                            onClick = { onRunPreset(preset) },
                        )
                        .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (busy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(13.dp),
                            strokeWidth = 1.8.dp,
                            color = colors.accent,
                        )
                    }
                    Text(
                        text = preset.label,
                        color = presetFg,
                        style = type.caption.copy(fontWeight = FontWeight.Medium),
                    )
                }
            }
        }
        PcCard(
            modifier = Modifier.padding(horizontal = PcDimens.ScreenPad),
            contentPadding = PaddingValues(12.dp),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(PcDimens.Space2),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(PcDimens.Space2),
                ) {
                    Spacer(modifier = Modifier.weight(1f))
                    PtzHoldDirectionButton(
                        dir = "up",
                        icon = Icons.Rounded.KeyboardArrowUp,
                        onPtzStart = onPtzStart,
                        onPtzStop = onPtzStop,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(modifier = Modifier.weight(1f))
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(PcDimens.Space2),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PtzHoldDirectionButton(
                        dir = "left",
                        icon = Icons.Rounded.KeyboardArrowLeft,
                        onPtzStart = onPtzStart,
                        onPtzStop = onPtzStop,
                        modifier = Modifier.weight(1f),
                    )
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(46.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "Hold to pan",
                            color = colors.textFaint,
                            style = type.micro,
                            maxLines = 1,
                        )
                    }
                    PtzHoldDirectionButton(
                        dir = "right",
                        icon = Icons.Rounded.KeyboardArrowRight,
                        onPtzStart = onPtzStart,
                        onPtzStop = onPtzStop,
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(PcDimens.Space2),
                ) {
                    Spacer(modifier = Modifier.weight(1f))
                    PtzHoldDirectionButton(
                        dir = "down",
                        icon = Icons.Rounded.KeyboardArrowDown,
                        onPtzStart = onPtzStart,
                        onPtzStop = onPtzStop,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun PtzHoldDirectionButton(
    dir: String,
    icon: ImageVector,
    onPtzStart: (String) -> Unit,
    onPtzStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val view = LocalView.current
    var held by remember { mutableStateOf(false) }

    Box(
        modifier = modifier
            .height(46.dp)
            .clip(RoundedCornerShape(PcDimens.RadiusSm))
            .background(if (held) colors.accent else colors.surfaceRaised)
            .pointerInput(dir) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    held = true
                    onPtzStart(dir)
                    waitForUpOrCancellation()
                    held = false
                    onPtzStop()
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = "Pan $dir",
            tint = if (held) colors.onAccent else colors.text,
            modifier = Modifier.size(24.dp),
        )
    }
}

@Composable
private fun StreamTelemetryLine(
    state: LinkState,
    hdDecoder: String?,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val parts = buildList {
        state.codec?.let { add(it) }
        state.size?.let { add(it) }
        (state.decoder ?: hdDecoder)?.let { add(it) }
        state.bufferMs?.let { add("buffer $it ms") }
        state.rttMs?.let { add("rtt $it ms") }
    }
    if (parts.isEmpty()) return
    Text(
        text = parts.joinToString(" · "),
        color = colors.textFaint,
        style = MonoTextStyle.copy(fontSize = 11.5.sp, lineHeight = 16.sp),
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}
