package com.neekhar.pccontrol.feature.settings

import android.Manifest
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.SmartToy
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VpnKey
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.neekhar.pccontrol.core.platform.ApkUpdateState
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.MonoTextStyle
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.LocalPcWindowInfo
import com.neekhar.pccontrol.core.ui.PcBottomSheet
import com.neekhar.pccontrol.core.ui.PcButton
import com.neekhar.pccontrol.core.ui.PcButtonVariant
import com.neekhar.pccontrol.core.ui.PcConfirmDialog
import com.neekhar.pccontrol.core.ui.PcDesktopTwoColumnRow
import com.neekhar.pccontrol.core.ui.PcErrorBanner
import com.neekhar.pccontrol.core.ui.PcListCard
import com.neekhar.pccontrol.core.ui.PcListRow
import com.neekhar.pccontrol.core.ui.PcScaffold
import com.neekhar.pccontrol.core.ui.PcSectionLabel
import com.neekhar.pccontrol.core.ui.PcSwitch
import com.neekhar.pccontrol.core.ui.pcHoverHighlight
import com.neekhar.pccontrol.core.ui.rememberAdaptiveHorizontalPadding
import com.neekhar.pccontrol.feature.auth.AuthSessionManager
import com.neekhar.pccontrol.feature.auth.AuthSessionState
import com.neekhar.pccontrol.feature.home.CatCamState
import com.neekhar.pccontrol.feature.root.RootViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    rootViewModel: RootViewModel,
    focusPcControls: Boolean,
    onControlsFocused: () -> Unit,
    onOpenRootApprovals: () -> Unit,
    onOpenAgentSettings: () -> Unit = {},
    onOpenAgentView: () -> Unit = {},
    onOpenConnectionSettings: (() -> Unit)? = null,
    mcpSummary: String? = null,
    onOpenMcpServers: (() -> Unit)? = null,
    authSession: AuthSessionState? = null,
    authSessionManager: AuthSessionManager? = null,
    onOpenSignIn: () -> Unit = {},
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val colors = LocalPcColors.current
    val isMember = authSession?.isMember == true
    val isAdmin = authSession == null || authSession.isAdmin
    var showForgetConfirm by remember { mutableStateOf(false) }
    var showThemeSheet by remember { mutableStateOf(false) }
    var showInlineConnectionScreen by remember { mutableStateOf(false) }
    var sharedAccessRefreshNonce by remember { mutableIntStateOf(0) }

    val smsPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        val allGranted = grants[Manifest.permission.READ_SMS] == true &&
            grants[Manifest.permission.RECEIVE_SMS] == true
        if (allGranted) {
            viewModel.onSmsPermissionsGranted(enableAndSync = true)
        } else {
            viewModel.onSmsPermissionsDenied()
        }
    }

    LifecycleResumeEffect(viewModel, isMember) {
        viewModel.onScreenResume()
        if (!isMember) {
            rootViewModel.refreshEnrollmentState()
            sharedAccessRefreshNonce += 1
        }
        onPauseOrDispose { viewModel.onScreenPause() }
    }

    if (!isMember && showInlineConnectionScreen && onOpenConnectionSettings == null) {
        BackHandler { showInlineConnectionScreen = false }
        ConnectionSettingsScreen(
            viewModel = viewModel,
            onBack = { showInlineConnectionScreen = false },
        )
        return
    }

    val openConnection = {
        if (onOpenConnectionSettings != null) {
            onOpenConnectionSettings()
        } else {
            showInlineConnectionScreen = true
        }
    }

    val windowInfo = LocalPcWindowInfo.current
    val isDesktop = windowInfo.isDesktopLayout
    val listState = rememberLazyListState()
    LaunchedEffect(focusPcControls, isDesktop) {
        if (focusPcControls) {
            listState.scrollToItem(if (isDesktop) 0 else 2) // PC controls follows Connection and Agent on mobile.
            onControlsFocused()
        }
    }

    PcScaffold(
        title = "Settings",
        listState = listState,
        applyNavigationBarPadding = false,
    ) { innerPadding ->
        val topPad = innerPadding.calculateTopPadding()
        val sidePad = rememberAdaptiveHorizontalPadding(
            maxWidth = if (isDesktop) 1160.dp else 840.dp,
            wideContent = isDesktop,
        )
        val pullState = rememberPullToRefreshState()

        val connectionSection: @Composable () -> Unit = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PcSectionLabel(label = "Connection")
                PcListCard {
                    PcListRow(
                        icon = Icons.Rounded.Dns,
                        title = state.serverInfo?.host?.takeIf { it.isNotBlank() }
                            ?: connectionHostSummary(state.serverInfo, state.savedServerUrl),
                        subtitle = if (state.connectionError.isNullOrBlank()) state.activeTransport.label
                            else "Offline · ${state.connectionError}",
                        onClick = openConnection,
                    )
                    PcListRow(
                        icon = Icons.Rounded.Visibility,
                        title = "Capture rules",
                        subtitle = "Proxy capture & website rewrites",
                        showDivider = false,
                        onClick = onOpenAgentView,
                    )
                }
            }
        }

        val agentSection: @Composable () -> Unit = {
            val agentSub = state.agentSummary?.let { a ->
                val name = when (a.engine) {
                    "gemini" -> "Gemini"
                    "kiro" -> "Kiro"
                    "codex" -> "Codex"
                    else -> "Claude"
                }
                val active = when (a.engine) {
                    "gemini" -> a.geminiActive
                    "kiro" -> a.kiroActive
                    "codex" -> a.codexActive
                    else -> a.claudeActive
                }
                when {
                    !a.available -> "Unavailable"
                    a.switching -> "$name · Switching…"
                    else -> "$name · ${if (active) "Running" else "Stopped"}"
                }
            } ?: "Harness, models & AI usage"

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PcSectionLabel(label = "Agent")
                PcListCard {
                    PcListRow(
                        icon = Icons.Rounded.SmartToy,
                        title = "Agent settings",
                        subtitle = agentSub,
                        showDivider = onOpenMcpServers != null,
                        onClick = onOpenAgentSettings,
                    )
                    if (onOpenMcpServers != null) {
                        PcListRow(
                            icon = Icons.Rounded.Extension,
                            title = "MCP Servers",
                            subtitleContent = {
                                Text(
                                    text = mcpSummary ?: "Tools agents can use",
                                    color = colors.textFaint,
                                    style = LocalPcType.current.caption.tabular(),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            showChevron = true,
                            showDivider = false,
                            onClick = onOpenMcpServers,
                        )
                    }
                }
            }
        }

        val pcControlsSection: @Composable () -> Unit = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PcSectionLabel(label = "PC controls")
                PcListCard {
                    val root by rootViewModel.uiState.collectAsStateWithLifecycle()
                    PcListRow(
                        icon = Icons.Rounded.Shield,
                        title = "Root approvals",
                        subtitle = root.enrollment.label,
                        onClick = onOpenRootApprovals,
                    )
                    KeyringListRow(
                        status = state.keyringStatus,
                        vaultSupported = state.keyringVaultSupported,
                        hasSaved = state.keyringHasSaved,
                        busy = state.keyringBusy,
                        error = state.keyringError,
                        notice = state.keyringNotice,
                        onUnlock = viewModel::unlockKeyringWithBiometricsOrPrompt,
                        onSavePassword = viewModel::openKeyringSaveSheet,
                        onForget = { showForgetConfirm = true },
                        onDismissNotice = viewModel::clearKeyringFeedback,
                    )
                    HorizontalDivider(modifier = Modifier.padding(start = 52.dp), color = colors.hairline)
                    VpnListRow(
                        state = state.vpnState,
                        pending = state.vpnPending,
                        busy = state.vpnBusy,
                        error = state.vpnError,
                        onToggle = viewModel::toggleVpn,
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(start = 52.dp),
                        color = colors.hairline,
                        thickness = 0.5.dp,
                    )
                    KeyboardLockListRow(
                        state = state.kbdLockState,
                        pending = state.kbdLockPending,
                        busy = state.kbdLockBusy,
                        error = state.kbdLockError,
                        onToggle = viewModel::toggleKbdLock,
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(start = 52.dp),
                        color = colors.hairline,
                        thickness = 0.5.dp,
                    )
                    CatCamsListRow(
                        state = state.catCamState,
                        pending = state.catCamPending,
                        busy = state.catCamBusy,
                        error = state.catCamError,
                        onToggle = viewModel::toggleCatCam,
                    )
                }
            }
        }

        val smsSyncSection: @Composable () -> Unit = {
            SmsSyncCard(
                enabled = state.smsSyncEnabled,
                permissionsGranted = state.smsPermissionsGranted,
                permissionDenied = state.smsPermissionDenied,
                tempOtpActive = state.smsTempOtpActive,
                tempOtpRemainingMs = state.smsTempOtpRemainingMs,
                lastSyncMs = state.smsLastSyncMs,
                lastSyncedCount = state.smsLastSyncedCount,
                serverTotalCount = state.smsServerTotalCount,
                syncing = state.smsSyncing,
                notice = state.smsSyncNotice,
                error = state.smsSyncError,
                onToggleSync = { wantEnable ->
                    if (!wantEnable) {
                        viewModel.setSmsSyncEnabled(false)
                    } else if (state.smsPermissionsGranted) {
                        viewModel.setSmsSyncEnabled(true)
                    } else {
                        smsPermissionLauncher.launch(
                            arrayOf(
                                Manifest.permission.READ_SMS,
                                Manifest.permission.RECEIVE_SMS,
                            ),
                        )
                    }
                },
                onToggleTempOtp = viewModel::toggleTempOtpAccess,
                onSyncNow = viewModel::syncSmsNow,
                onOpenAppInfo = viewModel::openAppDetailsSettings,
            )
        }

        val appSection: @Composable () -> Unit = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PcSectionLabel(label = "App")
                PcListCard {
                    PcListRow(
                        icon = Icons.Rounded.DarkMode,
                        title = "Theme",
                        trailing = state.themeMode.label,
                        showChevron = true,
                        showDivider = true,
                        onClick = { showThemeSheet = true },
                    )
                    AppUpdatesListRow(
                        currentVersionName = state.currentVersionName,
                        currentVersionCode = state.currentVersionCode,
                        latestRelease = state.latestRelease,
                        hasNewer = state.hasNewerApk,
                        checking = state.updateChecking,
                        error = state.updateError,
                        apkUpdateState = state.apkUpdateState,
                        onCheck = viewModel::checkForApkUpdate,
                        onDownloadInstall = viewModel::installLatestApk,
                    )
                }
            }
        }

        val diagnosticsSection: @Composable () -> Unit = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                DiagnosticsListCard(
                    fcm = state.fcmDiagnostics,
                    serverRegistered = state.fcmServerRegistered,
                    checking = state.fcmChecking,
                    crashCount = state.crashReports.size,
                    onRetryPush = viewModel::retryPushRegistration,
                    onOpenNotifSettings = viewModel::openNotificationSettings,
                    onOpenCrashViewer = { viewModel.setCrashViewerVisible(true) },
                )
            }
        }

        val accountSection: (@Composable () -> Unit)? = if (authSession != null && authSessionManager != null) {
            {
                AccountSection(
                    authSession = authSession,
                    authSessionManager = authSessionManager,
                    onOpenSignIn = onOpenSignIn,
                )
            }
        } else {
            null
        }

        val sharedAccessSection: (@Composable () -> Unit)? = if (isAdmin && authSessionManager != null) {
            {
                SharedAccessSection(
                    authSessionManager = authSessionManager,
                    refreshNonce = sharedAccessRefreshNonce,
                )
            }
        } else {
            null
        }

        val memberServerSection: @Composable () -> Unit = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PcSectionLabel(label = "Server")
                PcListCard {
                    PcListRow(
                        icon = Icons.Rounded.Dns,
                        title = state.serverInfo?.host?.takeIf { it.isNotBlank() }
                            ?: connectionHostSummary(state.serverInfo, state.savedApiUrl),
                        subtitle = if (state.connectionError.isNullOrBlank()) {
                            "Connected · ${state.activeTransport.label}"
                        } else {
                            "Offline · ${state.connectionError}"
                        },
                        showChevron = false,
                        showDivider = false,
                    )
                }
            }
        }

        val memberAppSection: @Composable () -> Unit = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PcSectionLabel(label = "App")
                PcListCard {
                    PcListRow(
                        icon = Icons.Rounded.DarkMode,
                        title = "Theme",
                        trailing = state.themeMode.label,
                        showChevron = true,
                        showDivider = true,
                        onClick = { showThemeSheet = true },
                    )
                    AppUpdatesListRow(
                        currentVersionName = state.currentVersionName,
                        currentVersionCode = state.currentVersionCode,
                        latestRelease = state.latestRelease,
                        hasNewer = state.hasNewerApk,
                        checking = state.updateChecking,
                        error = state.updateError,
                        apkUpdateState = state.apkUpdateState,
                        onCheck = viewModel::checkForApkUpdate,
                        onDownloadInstall = viewModel::installLatestApk,
                    )
                }
            }
        }

        PullToRefreshBox(
            isRefreshing = state.isRefreshing,
            onRefresh = {
                viewModel.refreshAll()
                if (!isMember) {
                    rootViewModel.refreshEnrollmentState()
                    sharedAccessRefreshNonce += 1
                }
            },
            state = pullState,
            indicator = {
                PullToRefreshDefaults.Indicator(
                    state = pullState,
                    isRefreshing = state.isRefreshing,
                    containerColor = colors.surfaceRaised,
                    color = colors.accent,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = topPad),
                )
            },
            modifier = Modifier.fillMaxSize(),
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = sidePad, end = sidePad, top = topPad, bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                if (isMember) {
                    if (isDesktop) {
                        item(key = "desktop_member_settings_grid") {
                            PcDesktopTwoColumnRow(
                                horizontalGap = 24.dp,
                                verticalGap = 24.dp,
                                left = {
                                    accountSection?.invoke()
                                    memberServerSection()
                                },
                                right = {
                                    memberAppSection()
                                },
                            )
                        }
                    } else {
                        if (accountSection != null) {
                            item(key = "section_account") { accountSection() }
                        }
                        item(key = "section_member_server") { memberServerSection() }
                        item(key = "section_member_app") { memberAppSection() }
                    }
                } else if (isDesktop) {
                    item(key = "desktop_settings_grid") {
                        PcDesktopTwoColumnRow(
                            horizontalGap = 24.dp,
                            verticalGap = 24.dp,
                            left = {
                                connectionSection()
                                sharedAccessSection?.invoke()
                                agentSection()
                                pcControlsSection()
                            },
                            right = {
                                accountSection?.invoke()
                                smsSyncSection()
                                appSection()
                                diagnosticsSection()
                            },
                        )
                    }
                } else {
                    item(key = "section_connection") { connectionSection() }
                    if (sharedAccessSection != null) {
                        item(key = "section_shared_access") { sharedAccessSection() }
                    }
                    item(key = "section_agent") { agentSection() }
                    item(key = "section_pc_controls") { pcControlsSection() }
                    item(key = "section_sms_sync") { smsSyncSection() }
                    if (accountSection != null) {
                        item(key = "section_account") { accountSection() }
                    }
                    item(key = "section_app") { appSection() }
                    item(key = "section_diagnostics") { diagnosticsSection() }
                }
            }
        }
    }

    if (showThemeSheet) {
        ThemePickerSheet(
            selected = state.themeMode,
            onSelect = { mode ->
                viewModel.setThemeMode(mode)
                showThemeSheet = false
            },
            onDismiss = { showThemeSheet = false },
        )
    }

    if (state.showKeyringSheet) {
        KeyringUnlockSheet(
            mode = state.keyringSheetMode,
            canSaveWithBiometrics = state.keyringVaultSupported,
            busy = state.keyringBusy,
            error = state.keyringError,
            onUnlock = viewModel::submitKeyringManualUnlock,
            onSavePassword = viewModel::saveKeyringPassword,
            onDismiss = viewModel::closeKeyringSheet,
        )
    }

    if (showForgetConfirm) {
        PcConfirmDialog(
            title = "Forget keyring password?",
            message = "Removes the encrypted password and its Keystore key from this phone. You can still unlock by typing it manually.",
            confirmLabel = "Forget",
            dismissLabel = "Cancel",
            confirmVariant = PcButtonVariant.Danger,
            onConfirm = {
                showForgetConfirm = false
                viewModel.forgetKeyringPassword()
            },
            onDismiss = { showForgetConfirm = false },
        )
    }

    if (state.showCrashViewer) {
        PcBottomSheet(
            onDismissRequest = { viewModel.setCrashViewerVisible(false) },
            contentPadding = PaddingValues(0.dp),
        ) {
            CrashReportsSheetContent(
                reports = state.crashReports,
                onClear = viewModel::clearCrashReports,
                onClose = { viewModel.setCrashViewerVisible(false) },
            )
        }
    }
}

@Composable
private fun VpnListRow(
    state: VpnState?,
    pending: Boolean?,
    busy: Boolean,
    error: String?,
    onToggle: (Boolean) -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val enabled = pending ?: state?.enabled ?: false
    val down = enabled && state != null && !state.tunnelUp
    val noPort = enabled && state != null && state.tunnelUp && state.forwardedPort == null
    val statusText = when {
        busy -> if (enabled) "Turning on…" else "Turning off…"
        !enabled -> "Off"
        down -> "Tunnel down"
        noPort -> "Connected · no forwarded port"
        else -> buildList {
            add("Proton VPN")
            state?.forwardedPort?.let { add(":$it") }
            state?.publicIp?.takeIf { it.isNotBlank() }?.let { add(it) }
        }.joinToString(" · ")
    }
    val dotColor = when {
        down || noPort -> colors.warn
        enabled -> colors.ok
        else -> colors.textFaint
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Shield,
                contentDescription = null,
                tint = if (down || noPort) colors.warn else colors.textDim,
                modifier = Modifier.size(20.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = "Torrent VPN",
                    color = colors.text,
                    style = type.cardTitle,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = statusText,
                        color = if (dotColor == colors.warn) colors.warn else colors.textFaint,
                        style = type.caption.tabular(),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            PcSwitch(
                checked = enabled,
                onCheckedChange = onToggle,
                enabled = state != null && !busy,
            )
        }

        val lastError = state?.lastError
        if (!error.isNullOrBlank()) {
            PcErrorBanner(message = error)
        } else if (!lastError.isNullOrBlank()) {
            Text(
                text = lastError,
                color = if (down) colors.warn else colors.textFaint,
                style = type.caption,
                modifier = Modifier.padding(start = 34.dp),
            )
        }
    }
}

@Composable
private fun KeyboardLockListRow(
    state: KbdLockState?,
    pending: Boolean?,
    busy: Boolean,
    error: String?,
    onToggle: (Boolean) -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val enabled = pending ?: state?.enabled ?: false
    val unavailable = state != null && !state.available
    val statusText = when {
        busy -> if (enabled) "Locking…" else "Unlocking…"
        unavailable -> "Unavailable"
        state == null -> "Checking…"
        enabled -> "Locked"
        else -> "Unlocked"
    }
    val dotColor = when {
        busy -> colors.warn
        unavailable || state == null -> colors.textFaint
        enabled -> colors.ok
        else -> colors.textFaint
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Keyboard,
                contentDescription = null,
                tint = colors.textDim,
                modifier = Modifier.size(20.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = "Keyboard lock",
                    color = colors.text,
                    style = type.cardTitle,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = statusText,
                        color = if (dotColor == colors.warn) colors.warn else colors.textFaint,
                        style = type.caption,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            PcSwitch(
                checked = enabled,
                onCheckedChange = onToggle,
                enabled = state != null && !unavailable && !busy,
            )
        }

        if (!error.isNullOrBlank()) {
            PcErrorBanner(message = error)
        }
    }
}

@Composable
private fun CatCamsListRow(
    state: CatCamState?,
    pending: Boolean?,
    busy: Boolean,
    error: String?,
    onToggle: (Boolean) -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val enabled = pending ?: state?.enabled ?: false
    val statusText = when {
        busy -> if (enabled) "Starting…" else "Stopping…"
        state == null -> "Checking…"
        enabled -> "On · Shown on Home"
        else -> "Off · Hidden on Home"
    }
    val dotColor = when {
        busy -> colors.warn
        state == null -> colors.textFaint
        enabled -> colors.ok
        else -> colors.textFaint
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Icon(
                imageVector = if (enabled) Icons.Rounded.Videocam else Icons.Rounded.VideocamOff,
                contentDescription = null,
                tint = colors.textDim,
                modifier = Modifier.size(20.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = "Cat cams",
                    color = colors.text,
                    style = type.cardTitle,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = statusText,
                        color = if (dotColor == colors.warn) colors.warn else colors.textFaint,
                        style = type.caption,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            PcSwitch(
                checked = enabled,
                onCheckedChange = onToggle,
                enabled = state != null && !busy,
            )
        }

        if (!error.isNullOrBlank()) {
            PcErrorBanner(message = error)
        }
    }
}

@Composable
private fun KeyringListRow(
    status: KeyringStatus?,
    vaultSupported: Boolean,
    hasSaved: Boolean,
    busy: Boolean,
    error: String?,
    notice: String?,
    onUnlock: () -> Unit,
    onSavePassword: () -> Unit,
    onForget: () -> Unit,
    onDismissNotice: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val locked = status?.locked == true
    val dotColor = when {
        status == null -> colors.textFaint
        locked -> colors.warn
        else -> colors.ok
    }
    val statusLine = remember(status, hasSaved) { keyringStatusSummary(status, hasSaved) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Icon(
                imageVector = if (locked) Icons.Rounded.Lock else Icons.Rounded.Fingerprint,
                contentDescription = null,
                tint = if (locked) colors.warn else colors.textDim,
                modifier = Modifier.size(20.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = "Keyring",
                    color = colors.text,
                    style = type.cardTitle,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = statusLine,
                        color = if (dotColor == colors.warn) colors.warn else colors.textFaint,
                        style = type.caption,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (locked) {
                PcButton(
                    label = "Unlock",
                    variant = PcButtonVariant.Primary,
                    compact = true,
                    busy = busy,
                    onClick = onUnlock,
                )
            } else if (vaultSupported && !hasSaved) {
                PcButton(
                    label = "Save",
                    variant = PcButtonVariant.Subtle,
                    compact = true,
                    enabled = !busy,
                    onClick = onSavePassword,
                )
            }
        }

        if (!error.isNullOrBlank()) {
            PcErrorBanner(message = error)
        }

        if (!notice.isNullOrBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 34.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = notice,
                    color = colors.textDim,
                    style = type.caption,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "Dismiss",
                    color = colors.accent,
                    style = type.caption.copy(fontWeight = FontWeight.Medium),
                    modifier = Modifier
                        .padding(start = 8.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(onClick = onDismissNotice)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }

        if (vaultSupported && (hasSaved || locked)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 34.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PcButton(
                    label = if (hasSaved) "Change password" else "Save password",
                    variant = PcButtonVariant.Subtle,
                    compact = true,
                    enabled = !busy,
                    onClick = onSavePassword,
                )
                if (hasSaved) {
                    PcButton(
                        label = "Forget",
                        variant = PcButtonVariant.Danger,
                        compact = true,
                        enabled = !busy,
                        onClick = onForget,
                    )
                }
            }
        }
    }
}

@Composable
private fun AppUpdatesListRow(
    currentVersionName: String,
    currentVersionCode: Int,
    latestRelease: ApkReleaseInfo?,
    hasNewer: Boolean,
    checking: Boolean,
    error: String?,
    apkUpdateState: ApkUpdateState,
    onCheck: () -> Unit,
    onDownloadInstall: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current

    val isDownloading = apkUpdateState is ApkUpdateState.Downloading
    val isVerifying = apkUpdateState is ApkUpdateState.Verifying
    val isReady = apkUpdateState is ApkUpdateState.ReadyToInstall
    val isApkError = apkUpdateState is ApkUpdateState.Error
    val isChecking = checking || apkUpdateState is ApkUpdateState.Checking
    val isBusy = isDownloading || isVerifying || isChecking

    val subtitle = when (apkUpdateState) {
        is ApkUpdateState.Downloading -> formatApkDownloadSubtitle(apkUpdateState)
        is ApkUpdateState.Verifying -> "Verifying SHA-256…"
        is ApkUpdateState.ReadyToInstall -> formatApkReadySubtitle(apkUpdateState.release)
        is ApkUpdateState.Error -> apkUpdateState.message.ifBlank { "APK update failed." }
        is ApkUpdateState.Checking -> "Checking GitHub Releases…"
        else -> when {
            hasNewer && latestRelease != null -> "v$currentVersionName → v${latestRelease.versionName} available"
            checking -> "Checking GitHub Releases…"
            !error.isNullOrBlank() -> error
            latestRelease != null -> "v$currentVersionName · Up to date"
            else -> "v$currentVersionName ($currentVersionCode)"
        }
    }
    val subtitleColor = when {
        isApkError -> colors.bad
        isDownloading || isVerifying || isReady -> colors.accent
        hasNewer -> colors.accent
        !error.isNullOrBlank() -> colors.bad
        else -> colors.textFaint
    }

    val rowClick: (() -> Unit)? = when {
        isBusy -> null
        isReady || isApkError || hasNewer -> onDownloadInstall
        else -> onCheck
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        PcListRow(
            icon = Icons.Rounded.SystemUpdate,
            title = "App updates",
            subtitleContent = {
                Text(
                    text = subtitle,
                    color = subtitleColor,
                    style = type.caption.tabular(),
                    maxLines = if (isApkError) 2 else 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            trailingContent = {
                when {
                    isBusy -> CircularProgressIndicator(
                        modifier = Modifier
                            .padding(end = 2.dp)
                            .size(16.dp),
                        strokeWidth = 2.dp,
                        color = colors.accent,
                    )
                    isApkError -> PcButton(
                        label = "Retry",
                        variant = PcButtonVariant.Subtle,
                        compact = true,
                        onClick = onDownloadInstall,
                    )
                    isReady || hasNewer -> PcButton(
                        label = "Install",
                        variant = PcButtonVariant.Primary,
                        compact = true,
                        onClick = onDownloadInstall,
                    )
                    else -> Text(
                        text = "Check",
                        color = colors.accent,
                        style = type.body.copy(fontWeight = FontWeight.Medium),
                        modifier = Modifier.padding(end = 2.dp),
                    )
                }
            },
            showChevron = false,
            showDivider = false,
            onClick = rowClick,
        )

        if (apkUpdateState is ApkUpdateState.Downloading) {
            val barModifier = Modifier
                .fillMaxWidth()
                .padding(start = 52.dp, end = 16.dp, bottom = 12.dp)
                .height(4.dp)
                .clip(RoundedCornerShape(999.dp))
            if (apkUpdateState.totalBytes > 0L) {
                LinearProgressIndicator(
                    progress = { apkUpdateState.progress.coerceIn(0f, 1f) },
                    modifier = barModifier,
                    color = colors.accent,
                    trackColor = colors.surfaceRaised,
                    strokeCap = StrokeCap.Round,
                )
            } else {
                LinearProgressIndicator(
                    modifier = barModifier,
                    color = colors.accent,
                    trackColor = colors.surfaceRaised,
                    strokeCap = StrokeCap.Round,
                )
            }
        }

        val releaseNotes = latestRelease?.releaseNotes
        if (hasNewer && !releaseNotes.isNullOrBlank()) {
            Text(
                text = releaseNotes,
                color = colors.textDim,
                style = type.caption,
                modifier = Modifier.padding(start = 52.dp, end = 16.dp, bottom = 12.dp),
            )
        }
    }
}

@Composable
private fun DiagnosticsListCard(
    fcm: FcmDiagnostics,
    serverRegistered: Boolean?,
    checking: Boolean,
    crashCount: Int,
    onRetryPush: () -> Unit,
    onOpenNotifSettings: () -> Unit,
    onOpenCrashViewer: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val fcmOk = fcm.notificationsEnabled && !fcm.token.isNullOrBlank() && serverRegistered == true
    val fcmStatus = when {
        !fcm.notificationsEnabled -> "Notifications off"
        checking && !fcmOk -> "Checking…"
        fcm.token.isNullOrBlank() -> fcm.error ?: "No FCM token"
        serverRegistered == true -> "Connected · registered"
        serverRegistered == false -> "Not registered on laptop"
        else -> "Token present"
    }
    val fcmDotColor = when {
        fcmOk -> colors.ok
        checking -> colors.textFaint
        else -> colors.warn
    }

    PcListCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 56.dp)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.NotificationsActive,
                contentDescription = null,
                tint = colors.textDim,
                modifier = Modifier.size(20.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = "Push notifications",
                    color = colors.text,
                    style = type.cardTitle,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = fcmStatus,
                        color = if (fcmDotColor == colors.warn) colors.warn else colors.textFaint,
                        style = type.caption,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (!fcm.notificationsEnabled) {
                PcButton(
                    label = "Allow",
                    variant = PcButtonVariant.Subtle,
                    compact = true,
                    onClick = onOpenNotifSettings,
                )
            } else if (checking && !fcmOk) {
                CircularProgressIndicator(
                    modifier = Modifier
                        .padding(end = 2.dp)
                        .size(16.dp),
                    strokeWidth = 2.dp,
                    color = colors.accent,
                )
            } else if (!fcmOk) {
                PcButton(
                    label = "Retry",
                    variant = PcButtonVariant.Subtle,
                    compact = true,
                    onClick = onRetryPush,
                )
            }
        }
        HorizontalDivider(
            modifier = Modifier.padding(start = 52.dp),
            color = colors.hairline,
            thickness = 0.5.dp,
        )
        PcListRow(
            icon = Icons.Rounded.BugReport,
            title = "Crash reports",
            trailing = if (crashCount == 0) "None" else "$crashCount",
            showChevron = true,
            showDivider = false,
            onClick = onOpenCrashViewer,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ThemePickerSheet(
    selected: ThemeMode,
    onSelect: (ThemeMode) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current

    PcBottomSheet(
        onDismissRequest = onDismiss,
        title = "Theme",
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(colors.surfaceRaised),
        ) {
            ThemeMode.entries.forEachIndexed { idx, mode ->
                if (idx > 0) {
                    HorizontalDivider(
                        modifier = Modifier.padding(start = 16.dp),
                        color = colors.hairline,
                        thickness = 0.5.dp,
                    )
                }
                val isSelected = mode == selected
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .pcHoverHighlight()
                        .clickable { onSelect(mode) }
                        .defaultMinSize(minHeight = 52.dp)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = mode.label,
                        color = colors.text,
                        style = type.cardTitle.copy(
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        ),
                    )
                    if (isSelected) {
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = "Selected",
                            tint = colors.accent,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CrashReportsSheetContent(
    reports: List<CrashReportEntry>,
    onClear: () -> Unit,
    onClose: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(start = 18.dp, end = 18.dp, top = 2.dp, bottom = 18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "Crash reports",
                color = colors.text,
                style = type.collapsedTitle,
            )
            if (reports.isNotEmpty()) {
                PcButton(
                    label = "Clear all",
                    variant = PcButtonVariant.Danger,
                    compact = true,
                    onClick = onClear,
                )
            }
        }

        if (reports.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(colors.surfaceRaised)
                    .padding(16.dp),
            ) {
                Text(
                    text = "No crash reports stored on this device.",
                    color = colors.textDim,
                    style = type.body,
                )
            }
        } else {
            reports.forEach { entry ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(colors.surfaceRaised)
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = entry.summary,
                        color = colors.text,
                        style = type.cardTitle.copy(fontWeight = FontWeight.SemiBold),
                    )
                    Text(
                        text = entry.timestamp,
                        color = colors.textFaint,
                        style = type.caption.tabular(),
                    )
                    SelectionContainer {
                        Text(
                            text = entry.stackTrace.take(1500),
                            color = colors.textDim,
                            style = MonoTextStyle,
                        )
                    }
                }
            }
        }

        PcButton(
            label = "Close",
            variant = PcButtonVariant.Subtle,
            onClick = onClose,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun SmsSyncCard(
    enabled: Boolean,
    permissionsGranted: Boolean,
    permissionDenied: Boolean,
    tempOtpActive: Boolean,
    tempOtpRemainingMs: Long,
    lastSyncMs: Long,
    lastSyncedCount: Int,
    serverTotalCount: Int?,
    syncing: Boolean,
    notice: String?,
    error: String?,
    onToggleSync: (Boolean) -> Unit,
    onToggleTempOtp: (Boolean) -> Unit,
    onSyncNow: () -> Unit,
    onOpenAppInfo: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val effectiveEnabled = enabled && permissionsGranted
    val footerText = when {
        syncing -> "Syncing last 30 days…"
        !notice.isNullOrBlank() -> notice
        else -> formatSmsLastSyncFooter(
            lastSyncMs = lastSyncMs,
            lastSyncedCount = lastSyncedCount,
            serverTotalCount = serverTotalCount,
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PcSectionLabel(label = "SMS sync")
        PcListCard {
            // Row 1: Financial SMS sync toggle + optional Android 13+ restricted-settings hint
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CloudSync,
                        contentDescription = null,
                        tint = if (effectiveEnabled) colors.text else colors.textDim,
                        modifier = Modifier.size(20.dp),
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "Financial SMS sync",
                            color = colors.text,
                            style = type.cardTitle,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = if (effectiveEnabled) {
                                "Bank & DLT alerts only · personal SMS & OTPs filtered out"
                            } else {
                                "Syncs transactional alerts only; drops personal numbers & OTPs"
                            },
                            color = colors.textFaint,
                            style = type.caption,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    PcSwitch(
                        checked = effectiveEnabled,
                        onCheckedChange = onToggleSync,
                        enabled = !syncing,
                    )
                }

                if (permissionDenied && !permissionsGranted) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 34.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.surfaceRaised)
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "SMS permission blocked or denied. On Android 13+, open App Info → tap ⋮ (top right) → Allow restricted settings, then enable again.",
                            color = colors.textDim,
                            style = type.caption,
                        )
                        PcButton(
                            label = "Open App Info",
                            variant = PcButtonVariant.Subtle,
                            compact = true,
                            onClick = onOpenAppInfo,
                        )
                    }
                }
            }

            HorizontalDivider(
                modifier = Modifier.padding(start = 52.dp),
                color = colors.hairline,
                thickness = 0.5.dp,
            )

            // Row 2: Temporary OTP access (10 min) toggle with live tabular-nums countdown
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.VpnKey,
                        contentDescription = null,
                        tint = if (tempOtpActive) colors.accent else colors.textDim,
                        modifier = Modifier.size(20.dp),
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "Temp OTP access (10 min)",
                            color = if (effectiveEnabled) colors.text else colors.textDim,
                            style = type.cardTitle,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (tempOtpActive) {
                            Text(
                                text = "Active · ${formatOtpCountdown(tempOtpRemainingMs)} left",
                                color = colors.accent,
                                style = type.caption.tabular().copy(fontWeight = FontWeight.Medium),
                                maxLines = 1,
                            )
                        }
                        Text(
                            text = "Forwards live incoming OTPs only for agent logins; auto-expires on phone & PC.",
                            color = colors.textFaint,
                            style = type.caption,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    PcSwitch(
                        checked = tempOtpActive,
                        onCheckedChange = onToggleTempOtp,
                        enabled = effectiveEnabled,
                    )
                }
            }

            HorizontalDivider(
                modifier = Modifier.padding(start = 16.dp),
                color = colors.hairline,
                thickness = 0.5.dp,
            )

            // Row 3: Subtle status footer + Sync now button
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = footerText,
                        color = if (!notice.isNullOrBlank()) colors.textDim else colors.textFaint,
                        style = type.caption.tabular(),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    PcButton(
                        label = "Sync now",
                        variant = PcButtonVariant.Subtle,
                        compact = true,
                        busy = syncing,
                        enabled = effectiveEnabled && !syncing,
                        onClick = onSyncNow,
                    )
                }
                if (!error.isNullOrBlank()) {
                    PcErrorBanner(message = error)
                }
            }
        }
    }
}
