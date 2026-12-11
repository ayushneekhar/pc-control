package com.neekhar.pccontrol.feature.tvremote

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Tv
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.ui.PcCard
import com.neekhar.pccontrol.core.ui.PcMotion
import com.neekhar.pccontrol.core.ui.pcPointerHand
import com.neekhar.pccontrol.core.ui.pcPressScale
import com.neekhar.pccontrol.core.ui.rememberReducedMotion
import com.neekhar.pccontrol.feature.watch.player.WatchMediaSegment
import com.neekhar.pccontrol.feature.watch.player.WatchPlayerHelpers
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayOpenGroup
import com.neekhar.pccontrol.feature.watch.voice.VoiceCallUiState
import kotlin.math.roundToInt

private data class NowPlayingSnapshot(
    val session: TvSessionResponse,
    val nowPlaying: TvNowPlaying,
    val deviceName: String,
    val activeSegment: WatchMediaSegment?,
)

@Composable
fun TvNowPlayingBar(
    state: TvRemoteUiState,
    resolveImageUrl: (String?) -> String?,
    onTogglePlayPause: () -> Unit,
    onOpenRemote: () -> Unit,
    modifier: Modifier = Modifier,
    onSkipSegment: ((WatchMediaSegment) -> Unit)? = null,
    syncPlayGroup: SyncPlayOpenGroup? = state.activeSyncPlayGroup,
    voiceState: VoiceCallUiState? = null,
    onToggleVoice: ((SyncPlayOpenGroup) -> Unit)? = null,
) {
    val reducedMotion = rememberReducedMotion()
    val liveSession = state.session
    val liveNowPlaying = liveSession?.nowPlaying
    val isVisible = liveSession != null &&
        liveSession.connected &&
        liveSession.isPlaying &&
        liveNowPlaying != null

    var lastSnapshot by remember { mutableStateOf<NowPlayingSnapshot?>(null) }
    if (isVisible && liveSession != null && liveNowPlaying != null) {
        lastSnapshot = NowPlayingSnapshot(
            session = liveSession,
            nowPlaying = liveNowPlaying,
            deviceName = state.deviceName,
            activeSegment = state.activeSegment,
        )
    }

    val visibilityState = remember {
        MutableTransitionState(initialState = if (reducedMotion) isVisible else false)
    }
    visibilityState.targetState = isVisible

    if (!visibilityState.currentState && !visibilityState.targetState) {
        return
    }

    val snapshot = lastSnapshot ?: return

    AnimatedVisibility(
        visibleState = visibilityState,
        enter = if (reducedMotion) {
            EnterTransition.None
        } else {
            slideInVertically(
                animationSpec = tween(durationMillis = PcMotion.FadeStandard, easing = PcMotion.EaseOut),
                initialOffsetY = { (it * 0.70f).roundToInt() },
            ) + fadeIn(
                animationSpec = tween(durationMillis = PcMotion.FadeFast, easing = PcMotion.EaseOut),
            ) + expandVertically(
                expandFrom = Alignment.Bottom,
                animationSpec = PcMotion.gentleSpec(reducedMotion = false),
            )
        },
        exit = if (reducedMotion) {
            ExitTransition.None
        } else {
            slideOutVertically(
                animationSpec = tween(durationMillis = PcMotion.FadeFast, easing = PcMotion.EaseIn),
                targetOffsetY = { (it * 0.70f).roundToInt() },
            ) + fadeOut(
                animationSpec = tween(durationMillis = PcMotion.FadeFast, easing = PcMotion.EaseIn),
            ) + shrinkVertically(
                shrinkTowards = Alignment.Bottom,
                animationSpec = PcMotion.gentleSpec(reducedMotion = false),
            )
        },
        label = "tvNowPlayingBarVisibility",
    ) {
        val colors = LocalPcColors.current
        val type = LocalPcType.current
        val session = snapshot.session
        val nowPlaying = snapshot.nowPlaying
        val posterUrl = resolveImageUrl(nowPlaying.posterUrl)
        val statusLabel = if (session.isPaused) {
            "Paused on ${snapshot.deviceName}"
        } else {
            "Playing on ${snapshot.deviceName}"
        }
        val statusLabelColor by animateColorAsState(
            targetValue = if (session.isPaused) colors.textDim else colors.accent,
            animationSpec = PcMotion.fadeSpec(PcMotion.FadeStandard, reducedMotion),
            label = "nowPlayingStatusLabelColor",
        )

        PcCard(
            modifier = modifier,
            contentPadding = PaddingValues(start = 12.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
            onClick = onOpenRemote,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .width(34.dp)
                        .height(50.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(colors.surfaceRaised),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Tv,
                        contentDescription = null,
                        tint = colors.textFaint,
                        modifier = Modifier.size(16.dp),
                    )
                    if (!posterUrl.isNullOrBlank()) {
                        AsyncImage(
                            model = posterUrl,
                            contentDescription = nowPlaying.name,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        TvMiniEqualizerBars(
                            playing = !session.isPaused,
                            playingColor = colors.accent,
                            pausedColor = colors.warn,
                        )
                        Text(
                            text = statusLabel,
                            color = statusLabelColor,
                            style = type.micro.copy(fontWeight = FontWeight.Medium),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (syncPlayGroup != null) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(colors.accentSoft)
                                    .padding(horizontal = 6.dp, vertical = 1.dp),
                            ) {
                                Text(
                                    text = "SyncPlay",
                                    color = colors.accent,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                    Text(
                        text = TvRemoteFormatters.miniBarTitle(nowPlaying),
                        color = colors.text,
                        style = type.cardTitle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                val activeSeg = snapshot.activeSegment
                var lastRenderedSeg by remember(nowPlaying.itemId) { mutableStateOf<WatchMediaSegment?>(null) }
                if (activeSeg != null) {
                    lastRenderedSeg = activeSeg
                }
                AnimatedVisibility(
                    visible = activeSeg != null && onSkipSegment != null,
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
                    label = "tvNowPlayingSkipPill",
                ) {
                    val seg = activeSeg ?: lastRenderedSeg
                    if (seg != null && onSkipSegment != null) {
                        val skipInteraction = remember { MutableInteractionSource() }
                        Row(
                            modifier = Modifier
                                .pcPressScale(interactionSource = skipInteraction, pressedScale = 0.95f)
                                .clip(RoundedCornerShape(999.dp))
                                .background(colors.surfaceRaised)
                                .border(1.dp, colors.accent, RoundedCornerShape(999.dp))
                                .pcPointerHand()
                                .clickable(
                                    role = Role.Button,
                                    interactionSource = skipInteraction,
                                    indication = ripple(),
                                ) { onSkipSegment(seg) }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.FastForward,
                                contentDescription = null,
                                tint = colors.accent,
                                modifier = Modifier.size(14.dp),
                            )
                            Text(
                                text = WatchPlayerHelpers.segmentButtonLabel(seg.type),
                                color = colors.text,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                            )
                        }
                    }
                }

                if (syncPlayGroup != null && onToggleVoice != null) {
                    val inVoice = voiceState?.isInRoom(syncPlayGroup.groupId) == true
                    val isMuted = inVoice && voiceState?.isMuted == true
                    val voiceInteraction = remember { MutableInteractionSource() }
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .pcPressScale(interactionSource = voiceInteraction, pressedScale = 0.92f)
                            .clip(CircleShape)
                            .background(
                                when {
                                    isMuted -> colors.badSoft
                                    inVoice -> colors.accentSoft
                                    else -> colors.surfaceRaised
                                },
                            )
                            .pcPointerHand()
                            .clickable(
                                role = Role.Button,
                                interactionSource = voiceInteraction,
                                indication = ripple(),
                            ) { onToggleVoice(syncPlayGroup) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = if (isMuted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                            contentDescription = when {
                                isMuted -> "Unmute voice"
                                inVoice -> "Mute voice"
                                else -> "Join voice"
                            },
                            tint = when {
                                isMuted -> colors.bad
                                inVoice || syncPlayGroup.voicePeers.isNotEmpty() -> colors.accent
                                else -> colors.text
                            },
                            modifier = Modifier.size(19.dp),
                        )
                    }
                }

                val playInteraction = remember { MutableInteractionSource() }
                val playPressed by playInteraction.collectIsPressedAsState()
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .pcPressScale(interactionSource = playInteraction, pressedScale = 0.92f)
                        .pcPointerHand()
                        .clickable(
                            role = Role.Button,
                            interactionSource = playInteraction,
                            indication = null,
                            onClick = onTogglePlayPause,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(colors.accentSoft)
                            .tvRadialPressOverlay(pressed = playPressed, color = colors.accent),
                        contentAlignment = Alignment.Center,
                    ) {
                        AnimatedContent(
                            targetState = session.isPaused,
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
                            label = "nowPlayingPlayPauseIcon",
                        ) { paused ->
                            Icon(
                                imageVector = if (paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                                contentDescription = if (paused) "Resume playback" else "Pause playback",
                                tint = colors.accent,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}
