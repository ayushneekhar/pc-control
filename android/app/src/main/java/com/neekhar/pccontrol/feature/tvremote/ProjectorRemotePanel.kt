package com.neekhar.pccontrol.feature.tvremote

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.SmartDisplay
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.PcDimens
import com.neekhar.pccontrol.core.ui.PcAnimatedVisibility
import com.neekhar.pccontrol.core.ui.PcBannerVisibility
import com.neekhar.pccontrol.core.ui.PcButton
import com.neekhar.pccontrol.core.ui.PcButtonVariant
import com.neekhar.pccontrol.core.ui.PcCard
import com.neekhar.pccontrol.core.ui.PcCompactTextField
import com.neekhar.pccontrol.core.ui.PcConfirmDialog
import com.neekhar.pccontrol.core.ui.PcContentCrossfade
import com.neekhar.pccontrol.core.ui.PcErrorBanner
import com.neekhar.pccontrol.core.ui.PcMotion
import com.neekhar.pccontrol.core.ui.PcPill
import com.neekhar.pccontrol.core.ui.PcSectionLabel
import com.neekhar.pccontrol.core.ui.PcSegmentedControl
import com.neekhar.pccontrol.core.ui.PcStatusDot
import com.neekhar.pccontrol.core.ui.PcTone
import com.neekhar.pccontrol.core.ui.pcPointerHand
import com.neekhar.pccontrol.core.ui.pcPressScale
import com.neekhar.pccontrol.core.ui.rememberReducedMotion
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

private data class QuickLaunchApp(
    val id: String,
    val label: String,
    val icon: ImageVector,
    val packages: Set<String>,
)

private val QUICK_LAUNCH_APPS = listOf(
    QuickLaunchApp(
        id = "jellyfin",
        label = "Jellyfin",
        icon = Icons.Rounded.Movie,
        packages = setOf("com.neekhar.jellyfinprojectortv", "org.jellyfin.androidtv"),
    ),
    QuickLaunchApp(
        id = "youtube",
        label = "YouTube",
        icon = Icons.Rounded.SmartDisplay,
        packages = setOf("com.google.android.youtube.tv", "com.google.android.youtube.tvmusic"),
    ),
)

@Composable
fun ProjectorRemotePanel(
    projectorName: String,
    projectorIsOn: Boolean,
    projectorPowerBusy: Boolean,
    remoteStatus: ProjectorRemoteStatusResponse?,
    inputMode: ProjectorRemoteInputMode,
    pairingBusy: Boolean,
    sendingText: Boolean,
    launchingApp: String?,
    errorMessage: String?,
    onSelectInputMode: (ProjectorRemoteInputMode) -> Unit,
    onStartPairing: () -> Unit,
    onFinishPairing: (String) -> Unit,
    onCancelPairing: () -> Unit,
    onUnpair: () -> Unit,
    onSendKey: (key: String, direction: String) -> Unit,
    onSendText: (text: String, onSuccess: () -> Unit) -> Unit,
    onLaunchApp: (app: String) -> Unit,
    onTogglePower: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var showKeyboard by remember { mutableStateOf(false) }
    var prevImeActive by remember { mutableStateOf(false) }
    var textInput by remember { mutableStateOf("") }
    var pinInput by remember { mutableStateOf("") }
    var showUnpairDialog by remember { mutableStateOf(false) }

    val paired = remoteStatus?.paired == true
    val connected = remoteStatus?.connected == true
    val pairingActive = remoteStatus?.pairingActive == true
    val imeActive = remoteStatus?.imeActive == true

    LaunchedEffect(pairingActive) {
        if (!pairingActive) {
            pinInput = ""
        }
    }

    LaunchedEffect(imeActive) {
        if (imeActive && !prevImeActive) {
            showKeyboard = true
        } else if (!imeActive && prevImeActive) {
            showKeyboard = false
        }
        prevImeActive = imeActive
    }

    LaunchedEffect(showKeyboard) {
        if (!showKeyboard) {
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
        }
    }

    if (showUnpairDialog) {
        PcConfirmDialog(
            title = "Unpair projector remote?",
            message = "This removes the saved TLS certificate for $projectorName. You can pair again in one tap anytime.",
            confirmLabel = "Unpair",
            confirmVariant = PcButtonVariant.Danger,
            confirmBusy = pairingBusy,
            onConfirm = {
                showUnpairDialog = false
                onUnpair()
            },
            onDismiss = { showUnpairDialog = false },
        )
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        PcBannerVisibility(
            visible = !errorMessage.isNullOrBlank(),
            label = "projectorRemoteError",
        ) {
            if (!errorMessage.isNullOrBlank()) {
                PcErrorBanner(
                    title = "Projector remote",
                    message = errorMessage,
                    tone = PcTone.Warn,
                )
            }
        }

        // 1. Inline Pairing Card (shown only when not yet paired; connected status lives in the top-right TV header)
        if (!paired) {
            ProjectorConnectionHeaderCard(
                projectorName = projectorName,
                remoteStatus = remoteStatus,
                pairingBusy = pairingBusy,
                pinInput = pinInput,
                onPinChange = { raw ->
                    val filtered = raw.filter { it.isLetterOrDigit() }.uppercase().take(8)
                    pinInput = filtered
                },
                onStartPairing = onStartPairing,
                onFinishPairing = {
                    if (pinInput.isNotBlank()) {
                        onFinishPairing(pinInput)
                    }
                },
                onCancelPairing = {
                    pinInput = ""
                    onCancelPairing()
                },
                onRequestUnpair = { showUnpairDialog = true },
            )
        }

        // 2. D-pad / Trackpad segmented toggle
        PcSegmentedControl(
            options = listOf("D-pad", "Trackpad"),
            selectedIndex = if (inputMode == ProjectorRemoteInputMode.DPAD) 0 else 1,
            onSelect = { idx ->
                onSelectInputMode(
                    if (idx == 0) ProjectorRemoteInputMode.DPAD else ProjectorRemoteInputMode.TRACKPAD,
                )
            },
        )

        // 3. Tactile D-pad or Trackpad surface
        PcContentCrossfade(
            targetState = inputMode,
            label = "projectorInputModeCrossfade",
        ) { mode ->
            if (mode == ProjectorRemoteInputMode.DPAD) {
                ProjectorDpadCard(
                    onSendKey = onSendKey,
                )
            } else {
                ProjectorTrackpadCard(
                    onSendKey = onSendKey,
                )
            }
        }

        // 4. Navigation & Hardware Controls
        ProjectorHardwareRow(
            projectorIsOn = projectorIsOn || remoteStatus?.isOn == true,
            projectorPowerBusy = projectorPowerBusy,
            isMuted = remoteStatus?.muted == true,
            keyboardOpen = showKeyboard,
            onSendKey = onSendKey,
            onTogglePower = onTogglePower,
            onToggleKeyboard = { showKeyboard = !showKeyboard },
        )

        // 5. Expandable Phone Keyboard bar
        PcAnimatedVisibility(
            visible = showKeyboard,
            label = "projectorKeyboardBar",
        ) {
            ProjectorKeyboardBar(
                value = textInput,
                sending = sendingText,
                placeholder = remoteStatus?.imeHint?.takeIf { it.isNotBlank() } ?: "Type into TV search box…",
                onValueChange = { textInput = it },
                onSendText = {
                    val toSend = textInput
                    if (toSend.isNotEmpty()) {
                        onSendText(toSend) {
                            textInput = ""
                            showKeyboard = false
                        }
                    }
                },
            )
        }

        // 6. Quick App Launcher Pills
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PcSectionLabel(
                label = if (paired && connected && !remoteStatus?.currentAppLabel.isNullOrBlank()) {
                    "Quick launch · Now in ${remoteStatus?.currentAppLabel}"
                } else {
                    "Quick launch"
                },
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                val reducedMotion = rememberReducedMotion()
                val activePkg = remoteStatus?.currentApp?.trim()?.lowercase()
                QUICK_LAUNCH_APPS.forEach { app ->
                    val isActive = activePkg != null && app.packages.any { it.equals(activePkg, ignoreCase = true) }
                    val isLaunching = launchingApp == app.id
                    val appInteraction = remember(app.id) { MutableInteractionSource() }
                    val appPressed by appInteraction.collectIsPressedAsState()
                    val bg by animateColorAsState(
                        targetValue = if (isActive) colors.accentSoft else colors.surface,
                        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                        label = "quickLaunchBg",
                    )
                    val borderColor by animateColorAsState(
                        targetValue = if (isActive) colors.accent.copy(alpha = 0.45f) else colors.hairline,
                        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                        label = "quickLaunchBorder",
                    )
                    val contentTint by animateColorAsState(
                        targetValue = if (isActive) colors.accent else colors.text,
                        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                        label = "quickLaunchTint",
                    )
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .pcPressScale(
                                interactionSource = appInteraction,
                                pressedScale = 0.96f,
                                enabled = launchingApp == null,
                            )
                            .defaultMinSize(minHeight = 48.dp)
                            .clip(RoundedCornerShape(PcDimens.RadiusLg))
                            .background(bg)
                            .tvRadialPressOverlay(pressed = appPressed, color = colors.accent, maxAlpha = 0.16f)
                            .border(0.5.dp, borderColor, RoundedCornerShape(PcDimens.RadiusLg))
                            .pcPointerHand()
                            .clickable(
                                enabled = launchingApp == null,
                                role = Role.Button,
                                interactionSource = appInteraction,
                                indication = ripple(),
                            ) {
                                onLaunchApp(app.id)
                            }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (isLaunching) {
                            CircularProgressIndicator(
                                color = colors.accent,
                                strokeWidth = 1.75.dp,
                                modifier = Modifier.size(15.dp),
                            )
                        } else {
                            Icon(
                                imageVector = app.icon,
                                contentDescription = app.label,
                                tint = if (isActive) colors.accent else colors.textDim,
                                modifier = Modifier.size(17.dp),
                            )
                        }
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = app.label,
                            color = contentTint,
                            fontSize = 13.5.sp,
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ProjectorConnectionHeaderCard(
    projectorName: String,
    remoteStatus: ProjectorRemoteStatusResponse?,
    pairingBusy: Boolean,
    pinInput: String,
    onPinChange: (String) -> Unit,
    onStartPairing: () -> Unit,
    onFinishPairing: () -> Unit,
    onCancelPairing: () -> Unit,
    onRequestUnpair: () -> Unit,
) {
    val colors = LocalPcColors.current
    val paired = remoteStatus?.paired == true
    val connected = remoteStatus?.connected == true
    val pairingActive = remoteStatus?.pairingActive == true

    val (dotTone, statusLabel) = when {
        pairingActive -> PcTone.Warn to "Waiting for PIN"
        paired && connected -> PcTone.Ok to "Connected"
        paired && !connected -> PcTone.Dim to "Asleep"
        else -> PcTone.Faint to "Not paired"
    }

    val appLabel = remoteStatus?.currentAppLabel?.takeIf { it.isNotBlank() && connected }
    val vol = remoteStatus?.volume
    val maxVol = remoteStatus?.maxVolume
    val muted = remoteStatus?.muted == true

    PcCard(contentPadding = PaddingValues(14.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PcStatusDot(tone = dotTone, size = 7.dp)
                    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text(
                            text = if (appLabel != null) "$statusLabel · $appLabel" else statusLabel,
                            color = colors.text,
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val sub = buildList {
                            add(projectorName)
                            remoteStatus?.ip?.takeIf { it.isNotBlank() }?.let { add(it) }
                            if (!paired && remoteStatus?.adbFallbackAvailable == true) {
                                add("ADB fallback active")
                            }
                        }.joinToString(" · ")
                        Text(
                            text = sub,
                            color = colors.textFaint,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (connected && vol != null && maxVol != null && maxVol > 0) {
                        PcPill(
                            label = if (muted) "Muted" else "Vol $vol/$maxVol",
                            tone = if (muted) PcTone.Warn else PcTone.Dim,
                        )
                    }
                    if (paired) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(colors.surfaceRaised)
                                .pcPointerHand()
                                .clickable(role = Role.Button, onClick = onRequestUnpair),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.LinkOff,
                                contentDescription = "Unpair projector remote",
                                tint = colors.textDim,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }

            if (!paired) {
                HorizontalDivider(thickness = 0.5.dp, color = colors.hairline)
                if (!pairingActive) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = "Pair once for instant Android TV Remote controls, phone keyboard typing, and live app status.",
                            color = colors.textDim,
                            fontSize = 13.sp,
                            lineHeight = 18.sp,
                        )
                        PcButton(
                            label = if (pairingBusy) "Starting pairing…" else "Pair projector remote",
                            onClick = onStartPairing,
                            variant = PcButtonVariant.Primary,
                            icon = Icons.Rounded.Cast,
                            busy = pairingBusy,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                } else {
                    val pinBringIntoView = remember { BringIntoViewRequester() }
                    val pinFocusRequester = remember { FocusRequester() }
                    val pinScope = rememberCoroutineScope()

                    LaunchedEffect(Unit) {
                        delay(120L)
                        runCatching { pinFocusRequester.requestFocus() }
                        delay(220L)
                        pinBringIntoView.bringIntoView()
                    }

                    Column(
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.bringIntoViewRequester(pinBringIntoView),
                    ) {
                        Text(
                            text = "Enter the 6-character code displayed on your projector screen.",
                            color = colors.textDim,
                            fontSize = 13.sp,
                            lineHeight = 18.sp,
                        )
                        PcCompactTextField(
                            value = pinInput,
                            onValueChange = onPinChange,
                            placeholder = "6-character PIN (e.g. A1B2C3)",
                            mono = true,
                            enabled = !pairingBusy,
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.Characters,
                                imeAction = ImeAction.Done,
                            ),
                            keyboardActions = KeyboardActions(
                                onDone = { onFinishPairing() },
                            ),
                            modifier = Modifier
                                .focusRequester(pinFocusRequester)
                                .onFocusChanged { focusState ->
                                    if (focusState.isFocused) {
                                        pinScope.launch {
                                            delay(220L)
                                            pinBringIntoView.bringIntoView()
                                        }
                                    }
                                },
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            PcButton(
                                label = "Cancel",
                                onClick = onCancelPairing,
                                variant = PcButtonVariant.Subtle,
                                enabled = !pairingBusy,
                                modifier = Modifier.weight(0.38f),
                            )
                            PcButton(
                                label = if (pairingBusy) "Pairing…" else "Complete pairing",
                                onClick = onFinishPairing,
                                variant = PcButtonVariant.Primary,
                                enabled = pinInput.length >= 4 && !pairingBusy,
                                busy = pairingBusy,
                                modifier = Modifier.weight(0.62f),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ProjectorDpadCard(
    onSendKey: (key: String, direction: String) -> Unit,
) {
    val colors = LocalPcColors.current
    PcCard(contentPadding = PaddingValues(vertical = 20.dp, horizontal = 16.dp)) {
        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.Center,
        ) {
            // Outer circular tactile D-pad ring
            Box(
                modifier = Modifier
                    .size(248.dp)
                    .clip(CircleShape)
                    .background(colors.surfaceRaised)
                    .border(0.5.dp, colors.hairline, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                // Up
                DpadDirectionTarget(
                    keyCode = "DPAD_UP",
                    icon = Icons.Rounded.KeyboardArrowUp,
                    contentDescription = "Up",
                    onSendKey = onSendKey,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 8.dp)
                        .size(width = 104.dp, height = 68.dp),
                )
                // Down
                DpadDirectionTarget(
                    keyCode = "DPAD_DOWN",
                    icon = Icons.Rounded.KeyboardArrowDown,
                    contentDescription = "Down",
                    onSendKey = onSendKey,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 8.dp)
                        .size(width = 104.dp, height = 68.dp),
                )
                // Left
                DpadDirectionTarget(
                    keyCode = "DPAD_LEFT",
                    icon = Icons.Rounded.KeyboardArrowLeft,
                    contentDescription = "Left",
                    onSendKey = onSendKey,
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .padding(start = 8.dp)
                        .size(width = 68.dp, height = 104.dp),
                )
                // Right
                DpadDirectionTarget(
                    keyCode = "DPAD_RIGHT",
                    icon = Icons.Rounded.KeyboardArrowRight,
                    contentDescription = "Right",
                    onSendKey = onSendKey,
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 8.dp)
                        .size(width = 68.dp, height = 104.dp),
                )

                // Center OK button
                DpadCenterOkButton(
                    onSendKey = onSendKey,
                    modifier = Modifier.size(86.dp),
                )
            }
        }
    }
}

@Composable
private fun DpadDirectionTarget(
    keyCode: String,
    icon: ImageVector,
    contentDescription: String,
    onSendKey: (key: String, direction: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val reducedMotion = rememberReducedMotion()
    val currentOnSendKey by rememberUpdatedState(onSendKey)
    var pressed by remember { mutableStateOf(false) }

    val pressScale by animateFloatAsState(
        targetValue = if (pressed && !reducedMotion) 0.93f else 1f,
        animationSpec = PcMotion.snappySpec(reducedMotion),
        label = "dpadDirScale",
    )
    val (nudgeX, nudgeY) = TvRemoteMotionMath.dpadPressNudgeDp(
        keyCode = keyCode,
        pressed = pressed,
        reducedMotion = reducedMotion,
    )
    val animNudgeX by animateFloatAsState(
        targetValue = nudgeX,
        animationSpec = PcMotion.snappySpec(reducedMotion),
        label = "dpadNudgeX",
    )
    val animNudgeY by animateFloatAsState(
        targetValue = nudgeY,
        animationSpec = PcMotion.snappySpec(reducedMotion),
        label = "dpadNudgeY",
    )
    val iconTint by animateColorAsState(
        targetValue = if (pressed) colors.accent else colors.text,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
        label = "dpadDirTint",
    )
    val pressBg by animateColorAsState(
        targetValue = if (pressed) colors.text.copy(alpha = 0.08f) else colors.surfaceRaised.copy(alpha = 0f),
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
        label = "dpadDirBg",
    )

    Box(
        modifier = modifier
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
                translationX = with(density) { animNudgeX.dp.toPx() }
                translationY = with(density) { animNudgeY.dp.toPx() }
            }
            .clip(RoundedCornerShape(24.dp))
            .background(pressBg)
            .tvRadialPressOverlay(pressed = pressed, color = colors.accent, maxAlpha = 0.24f)
            .pcPointerHand()
            .pointerInput(keyCode) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    pressed = true
                    var longSent = false
                    try {
                        val upBeforeLong = withTimeoutOrNull(LONG_PRESS_THRESHOLD_MS) {
                            waitForUpOrCancellation()
                        }
                        if (upBeforeLong != null) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            currentOnSendKey(keyCode, "SHORT")
                        } else {
                            longSent = true
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            currentOnSendKey(keyCode, "START_LONG")
                            waitForUpOrCancellation()
                        }
                    } finally {
                        pressed = false
                        if (longSent) {
                            currentOnSendKey(keyCode, "END_LONG")
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = iconTint,
            modifier = Modifier.size(32.dp),
        )
    }
}

@Composable
private fun DpadCenterOkButton(
    onSendKey: (key: String, direction: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val haptic = LocalHapticFeedback.current
    val reducedMotion = rememberReducedMotion()
    val currentOnSendKey by rememberUpdatedState(onSendKey)
    var pressed by remember { mutableStateOf(false) }

    val pressScale by animateFloatAsState(
        targetValue = if (pressed && !reducedMotion) 0.92f else 1f,
        animationSpec = PcMotion.snappySpec(reducedMotion),
        label = "dpadOkScale",
    )
    val bgColor by animateColorAsState(
        targetValue = if (pressed) colors.accentSoft else colors.surface,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
        label = "dpadOkBg",
    )
    val borderColor by animateColorAsState(
        targetValue = if (pressed) colors.accent else colors.hairline,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
        label = "dpadOkBorder",
    )
    val labelColor by animateColorAsState(
        targetValue = if (pressed) colors.accent else colors.text,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
        label = "dpadOkLabel",
    )

    Box(
        modifier = modifier
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .clip(CircleShape)
            .background(bgColor)
            .tvRadialPressOverlay(pressed = pressed, color = colors.accent, maxAlpha = 0.28f)
            .border(
                width = if (pressed) 1.dp else 0.75.dp,
                color = borderColor,
                shape = CircleShape,
            )
            .pcPointerHand()
            .pointerInput("DPAD_CENTER") {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    pressed = true
                    var longSent = false
                    try {
                        val upBeforeLong = withTimeoutOrNull(LONG_PRESS_THRESHOLD_MS) {
                            waitForUpOrCancellation()
                        }
                        if (upBeforeLong != null) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            currentOnSendKey("DPAD_CENTER", "SHORT")
                        } else {
                            longSent = true
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            currentOnSendKey("DPAD_CENTER", "START_LONG")
                            waitForUpOrCancellation()
                        }
                    } finally {
                        pressed = false
                        if (longSent) {
                            currentOnSendKey("DPAD_CENTER", "END_LONG")
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "OK",
            color = labelColor,
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun ProjectorTrackpadCard(
    onSendKey: (key: String, direction: String) -> Unit,
) {
    val colors = LocalPcColors.current
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val swipeStepPx = remember(density) { with(density) { 40.dp.toPx() } }
    val tapSlopPx = remember(density) { with(density) { 12.dp.toPx() } }
    val currentOnSendKey by rememberUpdatedState(onSendKey)

    var feedbackLabel by remember { mutableStateOf<String?>(null) }
    var feedbackSeq by remember { mutableStateOf(0) }

    LaunchedEffect(feedbackSeq) {
        if (feedbackSeq > 0) {
            delay(450L)
            feedbackLabel = null
        }
    }

    PcCard(contentPadding = PaddingValues(14.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(236.dp)
                .clip(RoundedCornerShape(PcDimens.RadiusMd))
                .background(colors.surfaceRaised)
                .border(0.5.dp, colors.hairline, RoundedCornerShape(PcDimens.RadiusMd))
                .pointerInput(swipeStepPx, tapSlopPx) {
                    awaitEachGesture {
                        val firstDown = awaitFirstDown(requireUnconsumed = false)
                        var maxPointers = 1
                        var accumX = 0f
                        var accumY = 0f
                        var totalDistX = 0f
                        var totalDistY = 0f
                        var swiped = false
                        var prevPos = firstDown.position

                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Main)
                            val activeChanges = event.changes.filter { it.pressed }
                            if (activeChanges.size > maxPointers) {
                                maxPointers = activeChanges.size
                            }
                            if (activeChanges.isEmpty()) {
                                break
                            }

                            if (maxPointers == 1) {
                                val primary = activeChanges.first()
                                val dx = primary.position.x - prevPos.x
                                val dy = primary.position.y - prevPos.y
                                prevPos = primary.position
                                accumX += dx
                                accumY += dy
                                totalDistX += abs(dx)
                                totalDistY += abs(dy)

                                if (abs(accumX) >= swipeStepPx || abs(accumY) >= swipeStepPx) {
                                    primary.consume()
                                    swiped = true
                                    val (dirKey, label) = if (abs(accumX) >= abs(accumY)) {
                                        if (accumX > 0f) "DPAD_RIGHT" to "Right" else "DPAD_LEFT" to "Left"
                                    } else {
                                        if (accumY > 0f) "DPAD_DOWN" to "Down" else "DPAD_UP" to "Up"
                                    }
                                    accumX = 0f
                                    accumY = 0f
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    feedbackLabel = label
                                    feedbackSeq += 1
                                    currentOnSendKey(dirKey, "SHORT")
                                }
                            }
                        }

                        if (!swiped) {
                            if (maxPointers >= 2) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                feedbackLabel = "Back"
                                feedbackSeq += 1
                                currentOnSendKey("BACK", "SHORT")
                            } else if (totalDistX < tapSlopPx && totalDistY < tapSlopPx) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                feedbackLabel = "OK"
                                feedbackSeq += 1
                                currentOnSendKey("DPAD_CENTER", "SHORT")
                            }
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(horizontal = 24.dp),
            ) {
                Text(
                    text = feedbackLabel ?: "Trackpad",
                    color = if (feedbackLabel != null) colors.accent else colors.textDim,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = "Swipe to navigate · Tap for OK · Two-finger tap for Back",
                    color = colors.textFaint,
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun ProjectorHardwareRow(
    projectorIsOn: Boolean,
    projectorPowerBusy: Boolean,
    isMuted: Boolean,
    keyboardOpen: Boolean,
    onSendKey: (key: String, direction: String) -> Unit,
    onTogglePower: () -> Unit,
    onToggleKeyboard: () -> Unit,
) {
    val colors = LocalPcColors.current
    val haptic = LocalHapticFeedback.current

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Spacious primary row: Back · Home · Play/Pause
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            RemoteActionTile(
                icon = Icons.AutoMirrored.Rounded.ArrowBack,
                label = "Back",
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onSendKey("BACK", "SHORT")
                },
                modifier = Modifier.weight(1f),
            )
            RemoteActionTile(
                icon = Icons.Rounded.Home,
                label = "Home",
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onSendKey("HOME", "SHORT")
                },
                modifier = Modifier.weight(1f),
            )
            RemoteActionTile(
                icon = Icons.Rounded.PlayArrow,
                label = "Play/Pause",
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onSendKey("MEDIA_PLAY_PAUSE", "SHORT")
                },
                modifier = Modifier.weight(1f),
            )
        }

        // Clean Volume (- / Mute / +) pill + Keyboard & Power buttons
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .height(54.dp)
                    .clip(RoundedCornerShape(PcDimens.RadiusLg))
                    .background(colors.surface)
                    .border(0.5.dp, colors.hairline, RoundedCornerShape(PcDimens.RadiusLg)),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                VolumePillRepeatableSegment(
                    icon = Icons.Rounded.Remove,
                    contentDescription = "Volume down",
                    keyCode = "VOLUME_DOWN",
                    onSendKey = onSendKey,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                )
                VerticalDivider(
                    modifier = Modifier.height(24.dp),
                    thickness = 0.5.dp,
                    color = colors.hairline,
                )
                val muteInteraction = remember { MutableInteractionSource() }
                val mutePressed by muteInteraction.collectIsPressedAsState()
                val reducedMotion = rememberReducedMotion()
                val muteBg by animateColorAsState(
                    targetValue = if (isMuted) colors.accentSoft else colors.surface,
                    animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                    label = "projMuteBg",
                )
                val muteTint by animateColorAsState(
                    targetValue = if (isMuted) colors.accent else colors.textDim,
                    animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                    label = "projMuteTint",
                )
                Box(
                    modifier = Modifier
                        .weight(0.9f)
                        .fillMaxHeight()
                        .pcPressScale(interactionSource = muteInteraction, pressedScale = 0.94f)
                        .background(muteBg)
                        .tvRadialPressOverlay(pressed = mutePressed, color = colors.accent, maxAlpha = 0.22f)
                        .pcPointerHand()
                        .clickable(
                            role = Role.Button,
                            interactionSource = muteInteraction,
                            indication = ripple(),
                        ) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSendKey("MUTE", "SHORT")
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    AnimatedContent(
                        targetState = isMuted,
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
                        label = "projMuteIcon",
                    ) { muted ->
                        Icon(
                            imageVector = if (muted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
                            contentDescription = if (muted) "Unmute" else "Mute",
                            tint = muteTint,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
                VerticalDivider(
                    modifier = Modifier.height(24.dp),
                    thickness = 0.5.dp,
                    color = colors.hairline,
                )
                VolumePillRepeatableSegment(
                    icon = Icons.Rounded.Add,
                    contentDescription = "Volume up",
                    keyCode = "VOLUME_UP",
                    onSendKey = onSendKey,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                )
            }

            RemoteCompactIconButton(
                icon = Icons.Rounded.Keyboard,
                contentDescription = "Keyboard",
                highlighted = keyboardOpen,
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onToggleKeyboard()
                },
            )

            RemoteCompactIconButton(
                icon = Icons.Rounded.PowerSettingsNew,
                contentDescription = if (projectorIsOn) "Turn projector off" else "Turn projector on",
                highlighted = projectorIsOn,
                busy = projectorPowerBusy,
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onTogglePower()
                },
            )
        }
    }
}

@Composable
private fun RemoteCompactIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    highlighted: Boolean = false,
    busy: Boolean = false,
) {
    val colors = LocalPcColors.current
    val reducedMotion = rememberReducedMotion()
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val bg by animateColorAsState(
        targetValue = if (highlighted) colors.accentSoft else colors.surface,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
        label = "remoteCompactBg",
    )
    val border by animateColorAsState(
        targetValue = if (highlighted) colors.accent.copy(alpha = 0.45f) else colors.hairline,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
        label = "remoteCompactBorder",
    )
    val tint by animateColorAsState(
        targetValue = if (highlighted) colors.accent else colors.text,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
        label = "remoteCompactTint",
    )

    Box(
        modifier = Modifier
            .size(54.dp)
            .pcPressScale(
                interactionSource = interactionSource,
                pressedScale = 0.93f,
                enabled = !busy,
            )
            .clip(RoundedCornerShape(PcDimens.RadiusLg))
            .background(bg)
            .tvRadialPressOverlay(pressed = pressed, color = colors.accent, maxAlpha = 0.22f)
            .border(0.5.dp, border, RoundedCornerShape(PcDimens.RadiusLg))
            .pcPointerHand()
            .clickable(
                enabled = !busy,
                role = Role.Button,
                interactionSource = interactionSource,
                indication = ripple(),
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (busy) {
            CircularProgressIndicator(
                color = colors.accent,
                strokeWidth = 1.75.dp,
                modifier = Modifier.size(18.dp),
            )
        } else {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = tint,
                modifier = Modifier.size(21.dp),
            )
        }
    }
}

@Composable
private fun RemoteActionTile(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
    busy: Boolean = false,
) {
    val colors = LocalPcColors.current
    val reducedMotion = rememberReducedMotion()
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val bg by animateColorAsState(
        targetValue = if (highlighted) colors.accentSoft else colors.surface,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
        label = "remoteTileBg",
    )
    val border by animateColorAsState(
        targetValue = if (highlighted) colors.accent.copy(alpha = 0.4f) else colors.hairline,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
        label = "remoteTileBorder",
    )
    val iconTint by animateColorAsState(
        targetValue = if (highlighted) colors.accent else colors.text,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
        label = "remoteTileIconTint",
    )
    val textTint by animateColorAsState(
        targetValue = if (highlighted) colors.accent else colors.textDim,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
        label = "remoteTileTextTint",
    )

    Column(
        modifier = modifier
            .pcPressScale(
                interactionSource = interactionSource,
                pressedScale = 0.95f,
                enabled = !busy,
            )
            .defaultMinSize(minHeight = 60.dp)
            .clip(RoundedCornerShape(PcDimens.RadiusLg))
            .background(bg)
            .tvRadialPressOverlay(pressed = pressed, color = colors.accent, maxAlpha = 0.20f)
            .border(0.5.dp, border, RoundedCornerShape(PcDimens.RadiusLg))
            .pcPointerHand()
            .clickable(
                enabled = !busy,
                role = Role.Button,
                interactionSource = interactionSource,
                indication = ripple(),
                onClick = onClick,
            )
            .padding(vertical = 10.dp, horizontal = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
    ) {
        if (busy) {
            CircularProgressIndicator(
                color = colors.accent,
                strokeWidth = 1.75.dp,
                modifier = Modifier.size(18.dp),
            )
        } else {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = iconTint,
                modifier = Modifier.size(21.dp),
            )
        }
        Text(
            text = label,
            color = textTint,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun VolumePillRepeatableSegment(
    icon: ImageVector,
    contentDescription: String,
    keyCode: String,
    onSendKey: (key: String, direction: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val haptic = LocalHapticFeedback.current
    val reducedMotion = rememberReducedMotion()
    val scope = rememberCoroutineScope()
    val currentOnSendKey by rememberUpdatedState(onSendKey)
    var pressed by remember { mutableStateOf(false) }

    val pressScale by animateFloatAsState(
        targetValue = if (pressed && !reducedMotion) 0.93f else 1f,
        animationSpec = PcMotion.snappySpec(reducedMotion),
        label = "volSegmentScale",
    )
    val bgColor by animateColorAsState(
        targetValue = if (pressed) colors.surfaceRaised else colors.surface,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
        label = "volSegmentBg",
    )
    val iconTint by animateColorAsState(
        targetValue = if (pressed) colors.accent else colors.text,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
        label = "volSegmentTint",
    )

    Box(
        modifier = modifier
            .background(bgColor)
            .tvRadialPressOverlay(pressed = pressed, color = colors.accent, maxAlpha = 0.24f)
            .pcPointerHand()
            .pointerInput(keyCode) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    pressed = true
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    currentOnSendKey(keyCode, "SHORT")
                    val repeatJob = scope.launch {
                        delay(VOLUME_REPEAT_INITIAL_DELAY_MS)
                        while (true) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            currentOnSendKey(keyCode, "SHORT")
                            delay(VOLUME_REPEAT_INTERVAL_MS)
                        }
                    }
                    try {
                        waitForUpOrCancellation()
                    } finally {
                        repeatJob.cancel()
                        pressed = false
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = iconTint,
            modifier = Modifier
                .size(21.dp)
                .graphicsLayer {
                    scaleX = pressScale
                    scaleY = pressScale
                },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ProjectorKeyboardBar(
    value: String,
    sending: Boolean,
    placeholder: String,
    onValueChange: (String) -> Unit,
    onSendText: () -> Unit,
) {
    val colors = LocalPcColors.current
    val haptic = LocalHapticFeedback.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val bringIntoViewRequester = remember { BringIntoViewRequester() }
    val focusRequester = remember { FocusRequester() }
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        delay(120L)
        runCatching { focusRequester.requestFocus() }
        keyboardController?.show()
        delay(220L)
        bringIntoViewRequester.bringIntoView()
    }

    PcCard(
        contentPadding = PaddingValues(12.dp),
        modifier = Modifier.bringIntoViewRequester(bringIntoViewRequester),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PcCompactTextField(
                value = value,
                onValueChange = onValueChange,
                placeholder = placeholder,
                enabled = !sending,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(
                    onSend = {
                        if (value.isNotEmpty()) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSendText()
                        }
                    },
                ),
                modifier = Modifier
                    .weight(1f)
                    .focusRequester(focusRequester)
                    .onFocusChanged { focusState ->
                        if (focusState.isFocused) {
                            scope.launch {
                                delay(220L)
                                bringIntoViewRequester.bringIntoView()
                            }
                        }
                    },
            )
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(PcDimens.RadiusMd))
                    .background(
                        if (value.isNotEmpty() && !sending) colors.accent else colors.surfaceRaised,
                    )
                    .pcPointerHand()
                    .clickable(enabled = value.isNotEmpty() && !sending, role = Role.Button) {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSendText()
                    },
                contentAlignment = Alignment.Center,
            ) {
                if (sending) {
                    CircularProgressIndicator(
                        color = colors.accent,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(18.dp),
                    )
                } else {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.Send,
                        contentDescription = "Send text to projector",
                        tint = if (value.isNotEmpty()) colors.onAccent else colors.textFaint,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
}

private const val LONG_PRESS_THRESHOLD_MS = 320L
private const val VOLUME_REPEAT_INITIAL_DELAY_MS = 350L
private const val VOLUME_REPEAT_INTERVAL_MS = 160L
