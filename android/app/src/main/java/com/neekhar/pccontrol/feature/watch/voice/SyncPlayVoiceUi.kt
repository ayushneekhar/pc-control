package com.neekhar.pccontrol.feature.watch.voice

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.BluetoothAudio
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.Headset
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.PhoneInTalk
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.PcDimens
import com.neekhar.pccontrol.core.theme.TabularNumStyle
import com.neekhar.pccontrol.core.ui.PcMotion
import com.neekhar.pccontrol.core.ui.pcPointerHand
import com.neekhar.pccontrol.core.ui.pcPressScale
import com.neekhar.pccontrol.core.ui.rememberReducedMotion
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayGroupState
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayHelpers
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayOpenGroup
import kotlinx.coroutines.delay
import java.util.Locale

/**
 * Returns a callback `(roomId, roomName) -> Unit` that requests `RECORD_AUDIO` at runtime
 * if needed before invoking [VoiceChatManager.joinRoom].
 */
@Composable
fun rememberVoiceJoinAction(
    voiceChatManager: VoiceChatManager?,
): (roomId: String, roomName: String?) -> Unit {
    var pendingJoin by remember { mutableStateOf<Pair<String, String?>?>(null) }

    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val req = pendingJoin
        pendingJoin = null
        if (req != null && voiceChatManager != null) {
            if (granted) {
                voiceChatManager.joinRoom(req.first, req.second)
            } else {
                // Triggers error feedback inside manager state
                voiceChatManager.joinRoom(req.first, req.second)
            }
        }
    }

    return remember(voiceChatManager, launcher) {
        { roomId: String, roomName: String? ->
            if (voiceChatManager != null) {
                if (voiceChatManager.hasMicPermission()) {
                    voiceChatManager.joinRoom(roomId, roomName)
                } else {
                    pendingJoin = roomId to roomName
                    launcher.launch(Manifest.permission.RECORD_AUDIO)
                }
            }
        }
    }
}

fun VoiceAudioRoute.iconVector(): ImageVector = when (this) {
    VoiceAudioRoute.BLUETOOTH -> Icons.Rounded.BluetoothAudio
    VoiceAudioRoute.WIRED_HEADSET -> Icons.Rounded.Headset
    VoiceAudioRoute.SPEAKER -> Icons.AutoMirrored.Rounded.VolumeUp
    VoiceAudioRoute.EARPIECE -> Icons.Rounded.PhoneInTalk
}

/**
 * Restrained dark Active SyncPlay Room card displayed at the top of Watch Home whenever
 * any SyncPlay room is open (including when Ayush is watching on his Lumio Projector TV).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ActiveSyncPlayRoomCard(
    group: SyncPlayOpenGroup,
    voiceState: VoiceCallUiState,
    onJoinVoice: () -> Unit,
    onToggleMute: () -> Unit,
    onCycleAudioRoute: () -> Unit,
    onLeaveVoice: () -> Unit,
    onOpenTvRemote: (() -> Unit)? = null,
    onWatchOnPhone: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val inThisRoomVoice = voiceState.isInRoom(group.groupId)
    val isVoiceConnecting = inThisRoomVoice && (
        voiceState.connectionState == VoiceConnectionState.CONNECTING ||
            voiceState.connectionState == VoiceConnectionState.RECONNECTING
        )
    val stateLabel = when (group.parsedState) {
        SyncPlayGroupState.PLAYING -> "Playing"
        SyncPlayGroupState.PAUSED -> "Paused"
        SyncPlayGroupState.WAITING -> "Waiting"
        SyncPlayGroupState.IDLE -> "Idle"
    }
    val liveDotColor = when {
        inThisRoomVoice && voiceState.connectionState == VoiceConnectionState.CONNECTED -> colors.accent
        group.parsedState == SyncPlayGroupState.PLAYING -> colors.accent
        group.parsedState == SyncPlayGroupState.WAITING -> colors.warn
        else -> colors.textDim
    }
    val headerTitle = if (group.includesCurrentUser) {
        "In SyncPlay Room"
    } else {
        "SyncPlay Room Active"
    }
    val roomVoicePeers = if (inThisRoomVoice) voiceState.peers else group.voicePeers
    val voicePresenceLabel = if (!inThisRoomVoice) {
        SyncPlayHelpers.formatVoicePresenceLabel(group.voicePeers)
    } else {
        null
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(PcDimens.RadiusLg))
            .background(colors.surface)
            .border(1.dp, colors.hairline, RoundedCornerShape(PcDimens.RadiusLg))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Header: live dot + room title + state pill
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(liveDotColor),
            )
            Text(
                text = headerTitle,
                color = colors.text,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(PcDimens.RadiusPill))
                    .background(
                        if (group.parsedState == SyncPlayGroupState.PLAYING) {
                            colors.accentSoft
                        } else {
                            colors.surfaceRaised
                        },
                    )
                    .padding(horizontal = 9.dp, vertical = 3.dp),
            ) {
                Text(
                    text = stateLabel,
                    color = if (group.parsedState == SyncPlayGroupState.PLAYING) colors.accent else colors.textDim,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                )
            }
        }

        // Now playing title & episode
        val npTitle = group.nowPlayingTitle?.takeIf { it.isNotBlank() }
        val npEp = group.nowPlayingEpisodeLabel?.takeIf { it.isNotBlank() }
        if (npTitle != null) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = npTitle,
                    color = colors.text,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (npEp != null) {
                    Text(
                        text = npEp,
                        color = colors.textDim,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        // Participants with device badges + voice speaking indicators
        if (group.participants.isNotEmpty()) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                group.participants.forEach { participant ->
                    val hasProjector = group.participantDevices.any {
                        it.userName.equals(participant, ignoreCase = true) && it.isProjector
                    }
                    val matchingVoicePeer = roomVoicePeers.firstOrNull {
                        it.userName.equals(participant, ignoreCase = true)
                    }
                    val isSelfInVoice = inThisRoomVoice &&
                        participant.equals(voiceState.selfUserName, ignoreCase = true)
                    val isSpeaking = when {
                        isSelfInVoice -> voiceState.isLocalSpeaking && !voiceState.isMuted
                        matchingVoicePeer != null -> matchingVoicePeer.speaking && !matchingVoicePeer.muted
                        else -> false
                    }
                    val isMuted = when {
                        isSelfInVoice -> voiceState.isMuted
                        matchingVoicePeer != null -> matchingVoicePeer.muted
                        else -> false
                    }
                    val inVoice = isSelfInVoice || matchingVoicePeer != null

                    val chipBorder = if (isSpeaking) colors.accent else colors.hairline
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(PcDimens.RadiusPill))
                            .background(if (isSpeaking) colors.accentSoft else colors.surfaceRaised)
                            .border(0.75.dp, chipBorder, RoundedCornerShape(PcDimens.RadiusPill))
                            .padding(horizontal = 9.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        if (hasProjector) {
                            Icon(
                                imageVector = Icons.Rounded.Tv,
                                contentDescription = null,
                                tint = colors.textDim,
                                modifier = Modifier.size(13.dp),
                            )
                        }
                        Text(
                            text = SyncPlayHelpers.formatParticipantWithDevice(participant, group.participantDevices),
                            color = colors.text,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                        )
                        if (inVoice) {
                            Icon(
                                imageVector = if (isMuted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                                contentDescription = if (isMuted) "Muted" else "In voice",
                                tint = when {
                                    isMuted -> colors.bad
                                    isSpeaking -> colors.accent
                                    else -> colors.textDim
                                },
                                modifier = Modifier.size(13.dp),
                            )
                        }
                    }
                }
            }
        }

        // Pre-join voice presence indicator ("Amrita in voice")
        if (voicePresenceLabel != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(colors.accent),
                )
                Text(
                    text = voicePresenceLabel,
                    color = colors.accent,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // Inline error message if voice failed
        if (!voiceState.error.isNullOrBlank() &&
            (inThisRoomVoice || voiceState.connectionState == VoiceConnectionState.ERROR)
        ) {
            Text(
                text = voiceState.error,
                color = colors.bad,
                fontSize = 12.sp,
                fontWeight = FontWeight.Normal,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        // Voice controls + quick actions
        if (inThisRoomVoice) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (isVoiceConnecting) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .height(40.dp)
                            .clip(RoundedCornerShape(PcDimens.RadiusMd))
                            .background(colors.surfaceRaised)
                            .padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator(
                            color = colors.accent,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(15.dp),
                        )
                        Text(
                            text = if (voiceState.connectionState == VoiceConnectionState.RECONNECTING) {
                                "Reconnecting voice…"
                            } else {
                                "Connecting voice…"
                            },
                            color = colors.text,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                        )
                    }
                } else {
                    VoiceCompactActionButton(
                        label = if (voiceState.isMuted) "Unmute" else "Mute",
                        icon = if (voiceState.isMuted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                        containerColor = if (voiceState.isMuted) colors.badSoft else colors.surfaceRaised,
                        contentColor = if (voiceState.isMuted) colors.bad else colors.text,
                        borderColor = if (voiceState.isLocalSpeaking && !voiceState.isMuted) colors.accent else null,
                        onClick = onToggleMute,
                        modifier = Modifier.weight(1f),
                    )
                    VoiceCompactActionButton(
                        label = voiceState.activeRoute.label,
                        icon = voiceState.activeRoute.iconVector(),
                        containerColor = colors.surfaceRaised,
                        contentColor = colors.text,
                        onClick = onCycleAudioRoute,
                        modifier = Modifier.weight(1f),
                    )
                }

                VoiceCompactActionButton(
                    label = "Leave",
                    icon = Icons.Rounded.CallEnd,
                    containerColor = colors.badSoft,
                    contentColor = colors.bad,
                    onClick = onLeaveVoice,
                )
            }

            if (onOpenTvRemote != null || onWatchOnPhone != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (onOpenTvRemote != null) {
                        VoiceCompactActionButton(
                            label = "Remote",
                            icon = Icons.Rounded.Tv,
                            containerColor = colors.surfaceRaised,
                            contentColor = colors.textDim,
                            onClick = onOpenTvRemote,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (onWatchOnPhone != null) {
                        VoiceCompactActionButton(
                            label = "Watch on Phone",
                            icon = Icons.Rounded.Smartphone,
                            containerColor = colors.surfaceRaised,
                            contentColor = colors.textDim,
                            onClick = onWatchOnPhone,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        } else {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                VoiceCompactActionButton(
                    label = "Join Voice",
                    icon = Icons.Rounded.Mic,
                    containerColor = colors.accent,
                    contentColor = colors.onAccent,
                    onClick = onJoinVoice,
                )
                if (onOpenTvRemote != null) {
                    VoiceCompactActionButton(
                        label = "Remote",
                        icon = Icons.Rounded.Tv,
                        containerColor = colors.surfaceRaised,
                        contentColor = colors.text,
                        onClick = onOpenTvRemote,
                    )
                }
                if (onWatchOnPhone != null) {
                    VoiceCompactActionButton(
                        label = "Watch on Phone",
                        icon = Icons.Rounded.Smartphone,
                        containerColor = colors.surfaceRaised,
                        contentColor = colors.text,
                        onClick = onWatchOnPhone,
                    )
                }
            }
        }
    }
}

/**
 * Compact SyncPlay room pill + quick Voice toggle displayed inside [TvRemoteScreen]
 * whenever the active TV/Projector session is part of a SyncPlay room.
 */
@Composable
fun TvSyncPlayVoicePill(
    group: SyncPlayOpenGroup,
    voiceState: VoiceCallUiState,
    onJoinVoice: () -> Unit,
    onToggleMute: () -> Unit,
    onLeaveVoice: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val inThisRoomVoice = voiceState.isInRoom(group.groupId)
    val participantsText = group.participants.joinToString(", ") {
        SyncPlayHelpers.formatParticipantWithDevice(it, group.participantDevices)
    }
    val voiceHint = if (!inThisRoomVoice) {
        SyncPlayHelpers.formatVoicePresenceLabel(group.voicePeers)
    } else if (voiceState.connectionState == VoiceConnectionState.CONNECTED) {
        if (voiceState.isMuted) "Voice muted" else "Voice · ${voiceState.activeRoute.label}"
    } else {
        "Connecting voice…"
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(colors.surface)
            .border(1.dp, colors.hairline, RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(
                    when {
                        inThisRoomVoice -> colors.accent
                        group.parsedState == SyncPlayGroupState.PLAYING -> colors.accent
                        group.parsedState == SyncPlayGroupState.WAITING -> colors.warn
                        else -> colors.textDim
                    },
                ),
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = "SyncPlay · ${group.state}",
                color = colors.text,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val subtitle = listOfNotNull(
                participantsText.takeIf { it.isNotBlank() },
                voiceHint,
            ).joinToString(" · ")
            if (subtitle.isNotBlank()) {
                Text(
                    text = subtitle,
                    color = if (voiceHint != null && !voiceState.isMuted) colors.accent else colors.textDim,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (inThisRoomVoice) {
            VoiceSmallIconButton(
                icon = if (voiceState.isMuted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                contentDescription = if (voiceState.isMuted) "Unmute" else "Mute",
                containerColor = if (voiceState.isMuted) colors.badSoft else colors.surfaceRaised,
                tint = if (voiceState.isMuted) colors.bad else colors.accent,
                onClick = onToggleMute,
            )
            VoiceSmallIconButton(
                icon = Icons.Rounded.CallEnd,
                contentDescription = "Leave voice",
                containerColor = colors.badSoft,
                tint = colors.bad,
                onClick = onLeaveVoice,
            )
        } else {
            val joinInteraction = remember { MutableInteractionSource() }
            Row(
                modifier = Modifier
                    .pcPressScale(interactionSource = joinInteraction, pressedScale = 0.95f)
                    .clip(RoundedCornerShape(PcDimens.RadiusPill))
                    .background(colors.accent)
                    .pcPointerHand()
                    .clickable(
                        role = Role.Button,
                        interactionSource = joinInteraction,
                        indication = ripple(),
                        onClick = onJoinVoice,
                    )
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Mic,
                    contentDescription = null,
                    tint = colors.onAccent,
                    modifier = Modifier.size(15.dp),
                )
                Text(
                    text = "Voice",
                    color = colors.onAccent,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                )
            }
        }
    }
}

/**
 * Persistent compact Voice Call bar pinned to the top of [PcAppShell] whenever Ayush is
 * actively in a voice call, so call status, Mute, Route, and Leave stay accessible from any tab.
 */
@Composable
fun PersistentVoiceCallBar(
    state: VoiceCallUiState,
    onToggleMute: () -> Unit,
    onCycleRoute: () -> Unit,
    onLeave: () -> Unit,
    onOpenWatch: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val reducedMotion = rememberReducedMotion()

    var nowMs by remember(state.connectedSinceMs) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(state.connectedSinceMs, state.connectionState) {
        if (state.connectionState == VoiceConnectionState.CONNECTED && state.connectedSinceMs != null) {
            while (true) {
                nowMs = System.currentTimeMillis()
                delay(1_000L)
            }
        }
    }

    val elapsedText = remember(state.connectedSinceMs, nowMs, state.connectionState) {
        val since = state.connectedSinceMs
        if (state.connectionState != VoiceConnectionState.CONNECTED || since == null) {
            null
        } else {
            val sec = ((nowMs - since) / 1_000L).coerceAtLeast(0L)
            val m = sec / 60L
            val s = sec % 60L
            "%d:%02d".format(Locale.US, m, s)
        }
    }

    val speakingPeer = state.speakingPeers.firstOrNull()
    val statusLine = when (state.connectionState) {
        VoiceConnectionState.CONNECTING -> "Connecting voice…"
        VoiceConnectionState.RECONNECTING -> "Reconnecting voice…"
        VoiceConnectionState.CONNECTED -> {
            when {
                speakingPeer != null -> "${SyncPlayHelpers.formatDisplayName(speakingPeer.userName)} speaking"
                state.isMuted -> "Muted"
                state.peers.isEmpty() -> "Waiting for partner"
                state.peers.size == 1 -> SyncPlayHelpers.formatDisplayName(state.peers.first().userName)
                else -> "${state.peers.size} in voice"
            }
        }
        else -> "Voice"
    }

    val dotColor by animateColorAsState(
        targetValue = when {
            state.connectionState == VoiceConnectionState.RECONNECTING -> colors.warn
            state.connectionState == VoiceConnectionState.CONNECTING -> colors.textDim
            state.isMuted -> colors.bad
            else -> colors.accent
        },
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
        label = "persistentVoiceDotColor",
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.surface)
            .statusBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onOpenWatch)
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = state.roomName?.takeIf { it.isNotBlank() } ?: "SyncPlay Voice",
                        color = colors.text,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (elapsedText != null) {
                        Text(
                            text = elapsedText,
                            color = colors.textDim,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            style = TabularNumStyle,
                            maxLines = 1,
                        )
                    }
                }
                Text(
                    text = statusLine,
                    color = if (speakingPeer != null || (state.isLocalSpeaking && !state.isMuted)) {
                        colors.accent
                    } else {
                        colors.textDim
                    },
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            VoiceSmallIconButton(
                icon = if (state.isMuted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                contentDescription = if (state.isMuted) "Unmute" else "Mute",
                containerColor = if (state.isMuted) colors.badSoft else colors.surfaceRaised,
                tint = if (state.isMuted) colors.bad else colors.text,
                onClick = onToggleMute,
            )
            VoiceSmallIconButton(
                icon = state.activeRoute.iconVector(),
                contentDescription = "Audio route: ${state.activeRoute.label}",
                containerColor = colors.surfaceRaised,
                tint = colors.text,
                onClick = onCycleRoute,
            )
            VoiceSmallIconButton(
                icon = Icons.Rounded.CallEnd,
                contentDescription = "Leave voice",
                containerColor = colors.badSoft,
                tint = colors.bad,
                onClick = onLeave,
            )
        }
        HorizontalDivider(thickness = 0.75.dp, color = colors.hairline)
    }
}

@Composable
private fun VoiceCompactActionButton(
    label: String,
    icon: ImageVector,
    containerColor: Color,
    contentColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    borderColor: Color? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(PcDimens.RadiusMd)
    Row(
        modifier = modifier
            .height(40.dp)
            .pcPressScale(interactionSource = interaction, pressedScale = 0.96f)
            .clip(shape)
            .background(containerColor)
            .then(if (borderColor != null) Modifier.border(1.dp, borderColor, shape) else Modifier)
            .pcPointerHand()
            .clickable(
                role = Role.Button,
                interactionSource = interaction,
                indication = ripple(),
                onClick = onClick,
            )
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = contentColor,
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = label,
            color = contentColor,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun VoiceSmallIconButton(
    icon: ImageVector,
    contentDescription: String,
    containerColor: Color,
    tint: Color,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .size(34.dp)
            .pcPressScale(interactionSource = interaction, pressedScale = 0.92f)
            .clip(CircleShape)
            .background(containerColor)
            .pcPointerHand()
            .clickable(
                role = Role.Button,
                interactionSource = interaction,
                indication = ripple(),
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(17.dp),
        )
    }
}
