package com.neekhar.pccontrol.feature.watch.voice

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PhoneInTalk
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.TabularNumStyle
import com.neekhar.pccontrol.core.ui.PcCard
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
 * Overlapping circular participant avatar stack reused by [ActiveSyncPlayRoomCard] (28dp)
 * and `TvRoomRow` (24dp).
 *
 * - `surfaceRaised` circles separated by a 2dp `surface` ring (becomes 2dp `accent` when speaking).
 * - Projector participant shows a `Tv` icon instead of an initial.
 * - Muted voice participant shows a bottom-right `MicOff` badge in `bad` on a `surface` circle.
 * - Shows at most 4 participants, followed by a "+N" circle if more exist.
 */
@Composable
fun SyncPlayAvatarStack(
    group: SyncPlayOpenGroup,
    voiceState: VoiceCallUiState,
    modifier: Modifier = Modifier,
    avatarSize: Dp = 28.dp,
    overlap: Dp = (-8).dp,
) {
    val colors = LocalPcColors.current
    if (group.participants.isEmpty()) return

    val inThisRoomVoice = voiceState.isInRoom(group.groupId)
    val roomVoicePeers = if (inThisRoomVoice) voiceState.peers else group.voicePeers
    val visibleParticipants = group.participants.take(4)
    val overflowCount = (group.participants.size - visibleParticipants.size).coerceAtLeast(0)
    val iconSize = if (avatarSize >= 28.dp) 14.dp else 12.dp
    val initialFontSize = if (avatarSize >= 28.dp) 12.sp else 11.sp

    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(overlap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        visibleParticipants.forEach { participant ->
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
            val initial = SyncPlayHelpers.formatDisplayName(participant)
                .firstOrNull()
                ?.uppercaseChar()
                ?.toString()
                ?: "?"

            Box(
                modifier = Modifier.size(avatarSize),
                contentAlignment = Alignment.Center,
            ) {
                // 2dp separation / speaking ring achieved via nested circles (no border modifier)
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(CircleShape)
                        .background(if (isSpeaking) colors.accent else colors.surface)
                        .padding(2.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .clip(CircleShape)
                            .background(colors.surfaceRaised),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (hasProjector) {
                            Icon(
                                imageVector = Icons.Rounded.Tv,
                                contentDescription = null,
                                tint = colors.text,
                                modifier = Modifier.size(iconSize),
                            )
                        } else {
                            Text(
                                text = initial,
                                color = colors.text,
                                fontSize = initialFontSize,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                            )
                        }
                    }
                }
                if (isMuted) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .size(14.dp)
                            .clip(CircleShape)
                            .background(colors.surface),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.MicOff,
                            contentDescription = "Muted",
                            tint = colors.bad,
                            modifier = Modifier.size(12.dp),
                        )
                    }
                }
            }
        }

        if (overflowCount > 0) {
            Box(
                modifier = Modifier
                    .size(avatarSize)
                    .clip(CircleShape)
                    .background(colors.surface)
                    .padding(2.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(CircleShape)
                        .background(colors.surfaceRaised),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "+$overflowCount",
                        color = colors.text,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/**
 * Subtle surfaceRaised action button (height 36dp, radius 12dp, no border) used for
 * "Join voice", "Remote", and "Watch on phone".
 */
@Composable
fun SyncPlaySubtleActionButton(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val interaction = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = modifier
            .height(36.dp)
            .pcPressScale(interactionSource = interaction, pressedScale = 0.96f)
            .clip(shape)
            .background(colors.surfaceRaised)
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
            tint = colors.textDim,
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = label,
            color = colors.text,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Restrained dark Watch party card displayed on Watch Home for active SyncPlay rooms
 * not already represented by the TV Now Playing bar.
 *
 * Call controls (mute, route, leave) live exclusively in [PersistentVoiceCallBar] (R1).
 */
@Composable
fun ActiveSyncPlayRoomCard(
    group: SyncPlayOpenGroup,
    voiceState: VoiceCallUiState,
    onJoinVoice: () -> Unit,
    onOpenTvRemote: (() -> Unit)? = null,
    onWatchOnPhone: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val inThisRoomVoice = voiceState.isInRoom(group.groupId)
    val stateLabel = when (group.parsedState) {
        SyncPlayGroupState.PLAYING -> "Playing"
        SyncPlayGroupState.PAUSED -> "Paused"
        SyncPlayGroupState.WAITING -> "Waiting"
        SyncPlayGroupState.IDLE -> "Idle"
    }
    val titleText = group.nowPlayingTitle?.takeIf { it.isNotBlank() }
        ?: group.groupName.ifBlank { "Watch party" }
    val presenceText = if (inThisRoomVoice) {
        "In voice"
    } else {
        SyncPlayHelpers.formatVoicePresenceLabel(group.voicePeers)
    }
    val metaText = listOfNotNull(
        group.nowPlayingEpisodeLabel?.takeIf { it.isNotBlank() },
        presenceText,
    ).joinToString(" · ")

    PcCard(
        modifier = modifier,
        contentPadding = PaddingValues(16.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = titleText,
                        color = colors.text,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = stateLabel,
                        color = colors.textDim,
                        fontSize = 12.5.sp,
                        maxLines = 1,
                    )
                }

                if (metaText.isNotEmpty()) {
                    Text(
                        text = metaText,
                        color = colors.textDim,
                        fontSize = 12.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                if (!voiceState.error.isNullOrBlank() &&
                    (inThisRoomVoice || voiceState.connectionState == VoiceConnectionState.ERROR)
                ) {
                    Text(
                        text = voiceState.error,
                        color = colors.bad,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Normal,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SyncPlayAvatarStack(
                    group = group,
                    voiceState = voiceState,
                    avatarSize = 28.dp,
                    overlap = (-8).dp,
                )

                Spacer(modifier = Modifier.weight(1f))

                if (!voiceState.isActive) {
                    SyncPlaySubtleActionButton(
                        label = "Join voice",
                        icon = Icons.Rounded.Mic,
                        onClick = onJoinVoice,
                    )
                }

                when {
                    onOpenTvRemote != null && onWatchOnPhone != null -> {
                        SyncPlaySubtleActionButton(
                            label = "Remote",
                            icon = Icons.Rounded.Tv,
                            onClick = onOpenTvRemote,
                        )
                        Box {
                            var menuExpanded by remember { mutableStateOf(false) }
                            VoiceGhostIconButton(
                                icon = Icons.Rounded.MoreVert,
                                contentDescription = "More room actions",
                                tint = colors.text,
                                onClick = { menuExpanded = true },
                            )
                            DropdownMenu(
                                expanded = menuExpanded,
                                onDismissRequest = { menuExpanded = false },
                                containerColor = colors.surfaceRaised,
                            ) {
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = "Watch on phone",
                                            color = colors.text,
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.Medium,
                                        )
                                    },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = Icons.Rounded.Smartphone,
                                            contentDescription = null,
                                            tint = colors.textDim,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    },
                                    onClick = {
                                        menuExpanded = false
                                        onWatchOnPhone()
                                    },
                                )
                            }
                        }
                    }

                    onOpenTvRemote != null -> {
                        SyncPlaySubtleActionButton(
                            label = "Remote",
                            icon = Icons.Rounded.Tv,
                            onClick = onOpenTvRemote,
                        )
                    }

                    onWatchOnPhone != null -> {
                        SyncPlaySubtleActionButton(
                            label = "Watch on phone",
                            icon = Icons.Rounded.Smartphone,
                            onClick = onWatchOnPhone,
                        )
                    }
                }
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
    val secondaryLine = if (elapsedText != null) "$statusLine · $elapsedText" else statusLine

    val dotColor by animateColorAsState(
        targetValue = when {
            state.connectionState == VoiceConnectionState.RECONNECTING -> colors.warn
            state.connectionState == VoiceConnectionState.CONNECTING -> colors.textFaint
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
                .height(52.dp)
                .clickable(onClick = onOpenWatch)
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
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
                Text(
                    text = state.roomName?.takeIf { it.isNotBlank() } ?: "SyncPlay Voice",
                    color = colors.text,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = secondaryLine,
                    color = colors.textDim,
                    style = TabularNumStyle.copy(fontSize = 12.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                VoiceGhostIconButton(
                    icon = if (state.isMuted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                    contentDescription = if (state.isMuted) "Unmute" else "Mute",
                    tint = if (state.isMuted) colors.bad else colors.text,
                    onClick = onToggleMute,
                )
                VoiceGhostIconButton(
                    icon = state.activeRoute.iconVector(),
                    contentDescription = "Audio route: ${state.activeRoute.label}",
                    tint = colors.textDim,
                    onClick = onCycleRoute,
                )
                VoiceLeaveIconButton(
                    onClick = onLeave,
                )
            }
        }
        HorizontalDivider(thickness = 0.75.dp, color = colors.hairline)
    }
}

@Composable
private fun VoiceGhostIconButton(
    icon: ImageVector,
    contentDescription: String,
    tint: Color,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .size(40.dp)
            .pcPressScale(interactionSource = interaction, pressedScale = 0.92f)
            .clip(CircleShape)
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
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun VoiceLeaveIconButton(
    onClick: () -> Unit,
) {
    val colors = LocalPcColors.current
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .padding(start = 2.dp)
            .size(36.dp)
            .pcPressScale(interactionSource = interaction, pressedScale = 0.92f)
            .clip(CircleShape)
            .background(colors.badSoft)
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
            imageVector = Icons.Rounded.CallEnd,
            contentDescription = "Leave voice",
            tint = colors.bad,
            modifier = Modifier.size(18.dp),
        )
    }
}
