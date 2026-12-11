package com.neekhar.pccontrol.feature.tvremote

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Group
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.neekhar.pccontrol.core.network.ApiResult
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.PcDimens
import com.neekhar.pccontrol.core.ui.BreathingDot
import com.neekhar.pccontrol.core.ui.PcBottomSheet
import com.neekhar.pccontrol.core.ui.PcButton
import com.neekhar.pccontrol.core.ui.PcButtonVariant
import com.neekhar.pccontrol.core.ui.PcEmptyState
import com.neekhar.pccontrol.core.ui.PcIconButton
import com.neekhar.pccontrol.core.ui.pcPointerHand
import com.neekhar.pccontrol.core.ui.pcPressScale
import kotlinx.coroutines.launch

/**
 * Reusable Smart Cast controller for Watch Hero, Continue Watching, Detail, Episode Browser,
 * and WatchPlayer Cast-to-TV handoff:
 * - 1 active device -> casts immediately with zero friction
 * - 2+ active devices (or long-press / forcePicker) -> opens [TvDevicePickerSheet]
 * - 0 active devices -> calls [onNoDevices] with a clear message
 */
class SmartCastController(
    private val launchCast: (forcePicker: Boolean, onTargetSelected: (TvDeviceInfo?) -> Unit) -> Unit,
    private val launchCastWithSyncPlay: (forcePicker: Boolean, onTargetSelected: (TvDeviceInfo?, Boolean) -> Unit) -> Unit = { fp, cb ->
        launchCast(fp) { dev -> cb(dev, false) }
    },
) {
    fun cast(
        forcePicker: Boolean = false,
        onTargetSelected: (TvDeviceInfo?) -> Unit,
    ) {
        launchCast(forcePicker, onTargetSelected)
    }

    fun castWithSyncPlay(
        forcePicker: Boolean = false,
        onTargetSelected: (TvDeviceInfo?, Boolean) -> Unit,
    ) {
        launchCastWithSyncPlay(forcePicker, onTargetSelected)
    }
}

private fun mergeStandbyProjector(
    onlineDevices: List<TvDeviceInfo>,
    projectorName: String,
): List<TvDeviceInfo> {
    val cleanName = projectorName.trim().ifBlank { "Lumio Arc 7" }
    val projectorAlreadyOnline = onlineDevices.any { dev ->
        dev.deviceName.equals(cleanName, ignoreCase = true) ||
            dev.deviceName.contains(cleanName, ignoreCase = true) ||
            dev.deviceName.contains("lumio", ignoreCase = true)
    }
    return if (projectorAlreadyOnline) {
        onlineDevices
    } else {
        onlineDevices + standbyProjectorDevice(cleanName)
    }
}

@Composable
fun rememberSmartCastController(
    tvRemoteViewModel: TvRemoteViewModel?,
    onNoDevices: (String) -> Unit,
): SmartCastController {
    val scope = rememberCoroutineScope()
    var showPicker by remember { mutableStateOf(false) }
    var pendingCastAction by remember { mutableStateOf<((TvDeviceInfo, Boolean) -> Unit)?>(null) }

    val tvState = tvRemoteViewModel?.uiState?.collectAsStateWithLifecycle()?.value

    if (showPicker && tvRemoteViewModel != null && tvState != null) {
        val pickerDevices = mergeStandbyProjector(
            onlineDevices = tvState.availableDevices,
            projectorName = tvState.projectorName,
        )
        TvDevicePickerSheet(
            devices = pickerDevices,
            loading = tvState.loadingDevices,
            selectedSessionId = tvState.selectedSessionId,
            selectedDeviceName = tvState.selectedDeviceName,
            onSelect = { device ->
                showPicker = false
                if (!device.isStandbyProjector) {
                    tvRemoteViewModel.selectDevice(device)
                }
                val action = pendingCastAction
                pendingCastAction = null
                action?.invoke(device, false)
            },
            onSelectWithSyncPlay = { device ->
                showPicker = false
                if (!device.isStandbyProjector) {
                    tvRemoteViewModel.selectDevice(device)
                }
                val action = pendingCastAction
                pendingCastAction = null
                action?.invoke(device, true)
            },
            onRefresh = { tvRemoteViewModel.refreshDevices() },
            onDismiss = {
                showPicker = false
                pendingCastAction = null
            },
            projectorName = tvState.projectorName,
            projectorIsOn = tvState.isProjectorOn,
            projectorPowerBusy = tvState.projectorPowerBusy,
            onPowerOnProjector = {
                tvRemoteViewModel.powerOnProjector()
            },
            onToggleProjectorPower = {
                tvRemoteViewModel.toggleProjectorPower()
            },
        )
    }

    return remember(tvRemoteViewModel, onNoDevices) {
        val launchWithFlag: (Boolean, Boolean, (TvDeviceInfo?, Boolean) -> Unit) -> Unit = { forcePicker, autoSyncPlay, onTargetSelected ->
            if (tvRemoteViewModel == null) {
                onTargetSelected(null, autoSyncPlay)
            } else {
                scope.launch {
                    val projectorName = tvRemoteViewModel.uiState.value.projectorName
                    when (val res = tvRemoteViewModel.fetchActiveDevices()) {
                        is ApiResult.Error -> {
                            onNoDevices(res.message)
                        }
                        is ApiResult.Success -> {
                            val devices = res.data
                            when {
                                devices.isEmpty() -> {
                                    val standby = standbyProjectorDevice(projectorName)
                                    if (!forcePicker) {
                                        onTargetSelected(standby, autoSyncPlay)
                                    } else {
                                        pendingCastAction = { picked, sp -> onTargetSelected(picked, sp || autoSyncPlay) }
                                        showPicker = true
                                    }
                                }
                                !forcePicker && (devices.size == 1 || autoSyncPlay) -> {
                                    val chosen = if (autoSyncPlay) {
                                        devices.firstOrNull { dev ->
                                            dev.deviceName.contains(projectorName, ignoreCase = true) ||
                                                dev.deviceName.contains("lumio", ignoreCase = true) ||
                                                dev.deviceName.contains("projector", ignoreCase = true)
                                        } ?: devices.first()
                                    } else {
                                        devices.first()
                                    }
                                    tvRemoteViewModel.selectDevice(chosen)
                                    onTargetSelected(chosen, autoSyncPlay)
                                }
                                else -> {
                                    pendingCastAction = { picked, sp -> onTargetSelected(picked, sp || autoSyncPlay) }
                                    showPicker = true
                                }
                            }
                        }
                    }
                }
            }
        }
        SmartCastController(
            launchCast = { forcePicker, onTargetSelected ->
                launchWithFlag(forcePicker, false) { dev, _ -> onTargetSelected(dev) }
            },
            launchCastWithSyncPlay = { forcePicker, onTargetSelected ->
                launchWithFlag(forcePicker, true, onTargetSelected)
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TvDevicePickerSheet(
    devices: List<TvDeviceInfo>,
    loading: Boolean,
    selectedSessionId: String?,
    selectedDeviceName: String?,
    onSelect: (TvDeviceInfo) -> Unit,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
    title: String = "Cast to TV",
    projectorName: String = "Lumio Arc 7",
    projectorIsOn: Boolean = false,
    projectorPowerBusy: Boolean = false,
    onPowerOnProjector: (() -> Unit)? = null,
    onToggleProjectorPower: (() -> Unit)? = null,
    onSelectWithSyncPlay: ((TvDeviceInfo) -> Unit)? = null,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current

    PcBottomSheet(
        onDismissRequest = onDismiss,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = PcDimens.Space3),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    color = colors.text,
                    style = type.collapsedTitle,
                )
                val onlineCount = devices.count { !it.isStandbyProjector }
                Text(
                    text = if (onlineCount == 0) {
                        "Tap projector to wake & play"
                    } else {
                        "$onlineCount ${if (onlineCount == 1) "device" else "devices"} online"
                    },
                    color = colors.textDim,
                    fontSize = 12.5.sp,
                )
            }
            if (loading) {
                CircularProgressIndicator(
                    color = colors.accent,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(20.dp),
                )
            } else {
                PcIconButton(
                    icon = Icons.Rounded.Refresh,
                    contentDescription = "Refresh TV devices",
                    onClick = onRefresh,
                    tint = colors.textDim,
                )
            }
        }

        if (devices.isEmpty()) {
            PcEmptyState(
                icon = Icons.Rounded.Tv,
                title = "No TVs open in Jellyfin",
                body = if (onPowerOnProjector != null && !projectorIsOn) {
                    "Power on $projectorName or open Jellyfin on any TV, then tap Refresh."
                } else {
                    "Open Jellyfin on any TV or projector, then tap Refresh."
                },
                action = {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (onPowerOnProjector != null && !projectorIsOn) {
                            PcButton(
                                label = if (projectorPowerBusy) "Waking…" else "Power on",
                                onClick = onPowerOnProjector,
                                variant = PcButtonVariant.Primary,
                                icon = Icons.Rounded.PowerSettingsNew,
                                busy = projectorPowerBusy,
                            )
                        }
                        PcButton(
                            label = "Refresh",
                            onClick = onRefresh,
                            variant = PcButtonVariant.Subtle,
                            icon = Icons.Rounded.Refresh,
                            busy = loading,
                        )
                    }
                },
            )
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(PcDimens.RadiusLg))
                    .background(colors.surfaceRaised),
            ) {
                devices.forEachIndexed { idx, device ->
                    val isStandby = device.isStandbyProjector
                    val isSelected = if (isStandby) {
                        false
                    } else {
                        when {
                            !selectedSessionId.isNullOrBlank() -> device.sessionId == selectedSessionId
                            !selectedDeviceName.isNullOrBlank() -> device.deviceName.equals(selectedDeviceName, ignoreCase = true)
                            else -> idx == 0
                        }
                    }
                    val subtitle = if (isStandby) {
                        device.client?.takeIf { it.isNotBlank() } ?: "Standby — tap to wake & play"
                    } else {
                        buildList {
                            device.client?.takeIf { it.isNotBlank() }?.let { add(it) }
                            if (device.isPlaying && !device.nowPlayingTitle.isNullOrBlank()) {
                                add("Playing ${device.nowPlayingTitle}")
                            } else if (device.isPlaying) {
                                add("Playing")
                            } else {
                                add("Ready")
                            }
                        }.joinToString(" · ")
                    }

                    val isProjectorDevice = isStandby ||
                        device.deviceName.contains(projectorName, ignoreCase = true) ||
                        device.deviceName.contains("lumio", ignoreCase = true) ||
                        device.deviceName.contains("projector", ignoreCase = true)
                    val rowPowerAction: (() -> Unit)? = when {
                        !isProjectorDevice -> null
                        onToggleProjectorPower != null -> onToggleProjectorPower
                        !projectorIsOn && onPowerOnProjector != null -> onPowerOnProjector
                        else -> null
                    }

                    val rowInteraction = remember(device.sessionId, device.deviceName) { MutableInteractionSource() }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .pcPressScale(interactionSource = rowInteraction, pressedScale = 0.98f)
                            .heightIn(min = 58.dp)
                            .clickable(
                                interactionSource = rowInteraction,
                                indication = ripple(),
                            ) { onSelect(device) }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            imageVector = when {
                                isStandby -> Icons.Rounded.PowerSettingsNew
                                device.isTv -> Icons.Rounded.Tv
                                else -> Icons.Rounded.Devices
                            },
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
                                Text(
                                    text = device.deviceName.ifBlank { "Jellyfin Device" },
                                    color = colors.text,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                if (isStandby) {
                                    Box(
                                        modifier = Modifier
                                            .size(6.dp)
                                            .clip(CircleShape)
                                            .background(colors.textFaint),
                                    )
                                } else {
                                    BreathingDot(
                                        color = colors.accent,
                                        size = 6.dp,
                                        breathing = device.isPlaying,
                                    )
                                }
                            }
                            if (subtitle.isNotEmpty()) {
                                Text(
                                    text = subtitle,
                                    color = colors.textFaint,
                                    fontSize = 12.5.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        if (rowPowerAction != null) {
                            val powerInteraction = remember(device.sessionId, "power") { MutableInteractionSource() }
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .pcPressScale(
                                        interactionSource = powerInteraction,
                                        pressedScale = 0.92f,
                                        enabled = !projectorPowerBusy,
                                    )
                                    .clip(CircleShape)
                                    .pcPointerHand(enabled = !projectorPowerBusy)
                                    .clickable(
                                        enabled = !projectorPowerBusy,
                                        role = Role.Button,
                                        interactionSource = powerInteraction,
                                        indication = ripple(),
                                        onClick = rowPowerAction,
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (projectorPowerBusy) {
                                    CircularProgressIndicator(
                                        color = colors.accent,
                                        strokeWidth = 1.75.dp,
                                        modifier = Modifier.size(16.dp),
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Rounded.PowerSettingsNew,
                                        contentDescription = if (projectorIsOn) "Turn projector off" else "Turn projector on",
                                        tint = if (projectorIsOn) colors.accent else colors.textDim,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                        }

                        if (isSelected) {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = "Selected",
                                tint = colors.accent,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }

                    if (idx < devices.lastIndex) {
                        HorizontalDivider(
                            color = colors.hairline,
                            thickness = 0.5.dp,
                            modifier = Modifier.padding(start = 46.dp),
                        )
                    }
                }
            }

            if (onSelectWithSyncPlay != null) {
                val projectorTarget = devices.firstOrNull { dev ->
                    dev.deviceName.contains(projectorName, ignoreCase = true) ||
                        dev.deviceName.contains("lumio", ignoreCase = true) ||
                        dev.isStandbyProjector
                } ?: devices.first()
                Spacer(modifier = Modifier.height(PcDimens.Space3))
                PcButton(
                    label = "Play on ${projectorTarget.deviceName.ifBlank { projectorName }} + SyncPlay",
                    onClick = { onSelectWithSyncPlay(projectorTarget) },
                    variant = PcButtonVariant.Subtle,
                    icon = Icons.Rounded.Group,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        Spacer(modifier = Modifier.height(PcDimens.Space2))
    }
}
