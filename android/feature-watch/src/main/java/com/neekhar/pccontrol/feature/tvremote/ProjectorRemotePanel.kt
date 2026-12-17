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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material.icons.rounded.Gamepad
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
import androidx.compose.material.icons.rounded.TouchApp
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.PcDimens
import com.neekhar.pccontrol.core.ui.LocalPcWindowInfo
import com.neekhar.pccontrol.core.ui.PcAnimatedVisibility
import com.neekhar.pccontrol.core.ui.PcBannerVisibility
import com.neekhar.pccontrol.core.ui.PcButton
import com.neekhar.pccontrol.core.ui.PcButtonVariant
import com.neekhar.pccontrol.core.ui.PcCard
import com.neekhar.pccontrol.core.ui.PcCompactTextField
import com.neekhar.pccontrol.core.ui.PcConfirmDialog
import com.neekhar.pccontrol.core.ui.PcContentCrossfade
import com.neekhar.pccontrol.core.ui.PcDesktopTwoColumnRow
import com.neekhar.pccontrol.core.ui.PcErrorBanner
import com.neekhar.pccontrol.core.ui.PcMotion
import com.neekhar.pccontrol.core.ui.PcPill
import com.neekhar.pccontrol.core.ui.PcSectionLabel
import com.neekhar.pccontrol.core.ui.PcStatusDot
import com.neekhar.pccontrol.core.ui.PcTone
import com.neekhar.pccontrol.core.ui.pcHoverHighlight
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
    val windowInfo = LocalPcWindowInfo.current
    val useDesktopConsole = windowInfo.isDesktopLayout
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var showKeyboard by remember { mutableStateOf(false) }
    var prevImeActive by remember { mutableStateOf(false) }
    var textInput by remember { mutableStateOf("") }
    var desktopTextFocused by remember { mutableStateOf(false) }
    var pinInput by remember { mutableStateOf("") }
    var showUnpairDialog by remember { mutableStateOf(false) }
    var firstTrackpadUse by rememberSaveable { mutableStateOf(true) }

    val paired = remoteStatus?.paired == true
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
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (useDesktopConsole && paired && !desktopTextFocused) {
                    Modifier.onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (event.key) {
                            Key.DirectionUp -> {
                                onSendKey("DPAD_UP", "SHORT")
                                true
                            }
                            Key.DirectionDown -> {
                                onSendKey("DPAD_DOWN", "SHORT")
                                true
                            }
                            Key.DirectionLeft -> {
                                onSendKey("DPAD_LEFT", "SHORT")
                                true
                            }
                            Key.DirectionRight -> {
                                onSendKey("DPAD_RIGHT", "SHORT")
                                true
                            }
                            Key.Enter, Key.NumPadEnter -> {
                                onSendKey("DPAD_CENTER", "SHORT")
                                true
                            }
                            Key.Backspace -> {
                                onSendKey("BACK", "SHORT")
                                true
                            }
                            Key.MoveHome -> {
                                onSendKey("HOME", "SHORT")
                                true
                            }
                            else -> false
                        }
                    }
                } else {
                    Modifier
                },
            ),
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

        PcDesktopTwoColumnRow(
            useTwoColumns = useDesktopConsole,
            leftWeight = 1f,
            rightWeight = 1.15f,
            horizontalGap = 24.dp,
            verticalGap = 16.dp,
            left = {
                // 2. Tactile D-pad or Trackpad surface (with inline top-right mode toggle)
                BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                    val surfaceSize = maxWidth.coerceAtMost(300.dp)
                    PcContentCrossfade(
                        targetState = inputMode,
                        label = "projectorInputModeCrossfade",
                    ) { mode ->
                        if (mode == ProjectorRemoteInputMode.DPAD) {
                            ProjectorDpadSurface(
                                diameter = surfaceSize,
                                onSendKey = onSendKey,
                                onSwitchToTrackpad = { onSelectInputMode(ProjectorRemoteInputMode.TRACKPAD) },
                            )
                        } else {
                            ProjectorTrackpadCard(
                                height = surfaceSize,
                                showHint = paired && firstTrackpadUse,
                                onFirstUse = { firstTrackpadUse = false },
                                onSendKey = onSendKey,
                                onSwitchToDpad = { onSelectInputMode(ProjectorRemoteInputMode.DPAD) },
                            )
                        }
                    }
                }
                if (useDesktopConsole && paired) {
                    Text(
                        text = "Keyboard: Arrow keys · Enter · Backspace",
                        color = colors.textFaint,
                        fontSize = 12.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            right = {
                // 4. Navigation & Hardware Controls
                ProjectorHardwareRow(
                    projectorIsOn = projectorIsOn || remoteStatus?.isOn == true,
                    projectorPowerBusy = projectorPowerBusy,
                    isMuted = remoteStatus?.muted == true,
                    keyboardOpen = showKeyboard || useDesktopConsole,
                    onSendKey = onSendKey,
                    onTogglePower = onTogglePower,
                    onToggleKeyboard = { showKeyboard = !showKeyboard },
                )

                // 5. Keyboard bar (always available on desktop; expandable on phone)
                if (useDesktopConsole) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .onFocusChanged { desktopTextFocused = it.hasFocus },
                    ) {
                        ProjectorKeyboardBar(
                            value = textInput,
                            sending = sendingText,
                            placeholder = remoteStatus?.imeHint?.takeIf { it.isNotBlank() } ?: "Send text to TV…",
                            onValueChange = { textInput = it },
                            onSendText = {
                                val toSend = textInput
                                if (toSend.isNotEmpty()) {
                                    onSendText(toSend) {
                                        textInput = ""
                                    }
                                }
                            },
                        )
                    }
                } else {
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
                }

                // 6. Quick App Launcher Tiles
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PcSectionLabel(label = "Apps")
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        val activePkg = remoteStatus?.currentApp?.trim()?.lowercase()
                        QUICK_LAUNCH_APPS.forEach { app ->
                            val isActive = activePkg != null && app.packages.any { it.equals(activePkg, ignoreCase = true) }
                            val isLaunching = launchingApp == app.id
                            val appInteraction = remember(app.id) { MutableInteractionSource() }
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .pcPressScale(
                                        interactionSource = appInteraction,
                                        pressedScale = 0.96f,
                                        enabled = launchingApp == null,
                                    )
                                    .height(48.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(colors.surface)
                                    .pcHoverHighlight(enabled = launchingApp == null, interactionSource = appInteraction)
                                    .clickable(
                                        enabled = launchingApp == null,
                                        role = Role.Button,
                                        interactionSource = appInteraction,
                                        indication = ripple(),
                                    ) {
                                        onLaunchApp(app.id)
                                    }
                                    .padding(horizontal = 14.dp),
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
                                    if (isActive) {
                                        Box(
                                            modifier = Modifier
                                                .size(6.dp)
                                                .clip(CircleShape)
                                                .background(colors.accent),
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                    }
                                    Icon(
                                        imageVector = app.icon,
                                        contentDescription = app.label,
                                        tint = colors.textDim,
                                        modifier = Modifier.size(17.dp),
                                    )
                                }
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = app.label,
                                    color = if (isActive) colors.text else colors.textDim,
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            },
        )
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
private fun InputModeToggleIcon(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .size(36.dp)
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
            tint = colors.textDim,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun ProjectorDpadSurface(
    diameter: Dp,
    onSendKey: (key: String, direction: String) -> Unit,
    onSwitchToTrackpad: () -> Unit,
) {
    val colors = LocalPcColors.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(diameter),
        contentAlignment = Alignment.Center,
    ) {
        // Circular tactile D-pad sitting directly on bg (surface fill, no outer card or border)
        Box(
            modifier = Modifier
                .size(diameter)
                .clip(CircleShape)
                .background(colors.surface),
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
                    .padding(top = 10.dp)
                    .size(width = 112.dp, height = 74.dp),
            )
            // Down
            DpadDirectionTarget(
                keyCode = "DPAD_DOWN",
                icon = Icons.Rounded.KeyboardArrowDown,
                contentDescription = "Down",
                onSendKey = onSendKey,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 10.dp)
                    .size(width = 112.dp, height = 74.dp),
            )
            // Left
            DpadDirectionTarget(
                keyCode = "DPAD_LEFT",
                icon = Icons.Rounded.KeyboardArrowLeft,
                contentDescription = "Left",
                onSendKey = onSendKey,
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = 10.dp)
                    .size(width = 74.dp, height = 112.dp),
            )
            // Right
            DpadDirectionTarget(
                keyCode = "DPAD_RIGHT",
                icon = Icons.Rounded.KeyboardArrowRight,
                contentDescription = "Right",
                onSendKey = onSendKey,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 10.dp)
                    .size(width = 74.dp, height = 112.dp),
            )

            // Center OK button
            DpadCenterOkButton(
                onSendKey = onSendKey,
                modifier = Modifier.size(92.dp),
            )
        }

        InputModeToggleIcon(
            icon = Icons.Rounded.TouchApp,
            contentDescription = "Use trackpad",
            onClick = onSwitchToTrackpad,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(8.dp),
        )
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
        targetValue = if (pressed) colors.accentSoft else colors.surfaceRaised,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
        label = "dpadOkBg",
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
    height: Dp,
    showHint: Boolean,
    onFirstUse: () -> Unit,
    onSendKey: (key: String, direction: String) -> Unit,
    onSwitchToDpad: () -> Unit,
) {
    val colors = LocalPcColors.current
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val swipeStepPx = remember(density) { with(density) { 40.dp.toPx() } }
    val tapSlopPx = remember(density) { with(density) { 12.dp.toPx() } }
    val currentOnSendKey by rememberUpdatedState(onSendKey)
    val currentOnFirstUse by rememberUpdatedState(onFirstUse)

    var feedbackLabel by remember { mutableStateOf<String?>(null) }
    var feedbackSeq by remember { mutableStateOf(0) }

    LaunchedEffect(feedbackSeq) {
        if (feedbackSeq > 0) {
            delay(450L)
            feedbackLabel = null
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(height)
            .clip(RoundedCornerShape(PcDimens.RadiusLg))
            .background(colors.surface),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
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
                                    currentOnFirstUse()
                                    currentOnSendKey(dirKey, "SHORT")
                                }
                            }
                        }

                        if (!swiped) {
                            if (maxPointers >= 2) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                feedbackLabel = "Back"
                                feedbackSeq += 1
                                currentOnFirstUse()
                                currentOnSendKey("BACK", "SHORT")
                            } else if (totalDistX < tapSlopPx && totalDistY < tapSlopPx) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                feedbackLabel = "OK"
                                feedbackSeq += 1
                                currentOnFirstUse()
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
                if (showHint) {
                    Text(
                        text = "Swipe to navigate · Tap for OK · Two-finger tap for Back",
                        color = colors.textFaint,
                        fontSize = 12.sp,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }

        InputModeToggleIcon(
            icon = Icons.Rounded.Gamepad,
            contentDescription = "Use D-pad",
            onClick = onSwitchToDpad,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(8.dp),
        )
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
        // Row A: 4 equal circular 52dp buttons (Back · Home · Play/Pause · Keyboard)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                RemoteCircleButton(
                    icon = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "Back",
                    tint = colors.text,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSendKey("BACK", "SHORT")
                    },
                )
            }
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                RemoteCircleButton(
                    icon = Icons.Rounded.Home,
                    contentDescription = "Home",
                    tint = colors.text,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSendKey("HOME", "SHORT")
                    },
                )
            }
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                RemoteCircleButton(
                    icon = Icons.Rounded.PlayArrow,
                    contentDescription = "Play/Pause",
                    tint = colors.text,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSendKey("MEDIA_PLAY_PAUSE", "SHORT")
                    },
                )
            }
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                RemoteCircleButton(
                    icon = Icons.Rounded.Keyboard,
                    contentDescription = "Keyboard",
                    tint = if (keyboardOpen) colors.accent else colors.text,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onToggleKeyboard()
                    },
                )
            }
        }

        // Row B: Volume rocker pill (− | mute | +) + Power circular 52dp button
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .weight(3f)
                    .height(52.dp)
                    .clip(CircleShape)
                    .background(colors.surface),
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
                    modifier = Modifier.height(22.dp),
                    thickness = 0.5.dp,
                    color = colors.hairline,
                )
                val muteInteraction = remember { MutableInteractionSource() }
                val reducedMotion = rememberReducedMotion()
                val muteTint by animateColorAsState(
                    targetValue = if (isMuted) colors.bad else colors.text,
                    animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                    label = "projMuteTint",
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .pcPressScale(interactionSource = muteInteraction, pressedScale = 0.94f)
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
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
                VerticalDivider(
                    modifier = Modifier.height(22.dp),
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

            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                RemoteCircleButton(
                    icon = Icons.Rounded.PowerSettingsNew,
                    contentDescription = if (projectorIsOn) "Turn projector off" else "Turn projector on",
                    tint = if (projectorIsOn) colors.accent else colors.textDim,
                    busy = projectorPowerBusy,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onTogglePower()
                    },
                )
            }
        }
    }
}

@Composable
private fun RemoteCircleButton(
    icon: ImageVector,
    contentDescription: String,
    tint: Color,
    onClick: () -> Unit,
    busy: Boolean = false,
) {
    val colors = LocalPcColors.current
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .size(52.dp)
            .pcPressScale(
                interactionSource = interactionSource,
                pressedScale = 0.93f,
                enabled = !busy,
            )
            .clip(CircleShape)
            .background(colors.surface)
            .pcPointerHand(enabled = !busy)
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
                modifier = Modifier.size(22.dp),
            )
        }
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
