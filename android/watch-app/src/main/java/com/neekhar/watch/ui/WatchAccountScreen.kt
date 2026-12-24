package com.neekhar.watch.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ExitToApp
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.WbSunny
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.neekhar.pccontrol.core.network.ApiTransport
import com.neekhar.pccontrol.core.platform.ApkUpdateLogic
import com.neekhar.pccontrol.core.platform.ApkUpdateState
import com.neekhar.pccontrol.core.theme.PcTheme
import com.neekhar.pccontrol.core.theme.ThemeMode
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.LocalPcWindowInfo
import com.neekhar.pccontrol.core.ui.PcButton
import com.neekhar.pccontrol.core.ui.PcButtonVariant
import com.neekhar.pccontrol.core.ui.PcCard
import com.neekhar.pccontrol.core.ui.PcCompactTextField
import com.neekhar.pccontrol.core.ui.PcConfirmDialog
import com.neekhar.pccontrol.core.ui.PcDesktopTwoColumnRow
import com.neekhar.pccontrol.core.ui.PcErrorBanner
import com.neekhar.pccontrol.core.ui.PcFormat
import com.neekhar.pccontrol.core.ui.PcKeyValueRow
import com.neekhar.pccontrol.core.ui.PcListCard
import com.neekhar.pccontrol.core.ui.PcListRow
import com.neekhar.pccontrol.core.ui.PcPill
import com.neekhar.pccontrol.core.ui.PcProgressBar
import com.neekhar.pccontrol.core.ui.PcScaffold
import com.neekhar.pccontrol.core.ui.PcSectionLabel
import com.neekhar.pccontrol.core.ui.PcSegmentOption
import com.neekhar.pccontrol.core.ui.PcSegmentedControl
import com.neekhar.pccontrol.core.ui.PcTone
import com.neekhar.pccontrol.core.ui.rememberAdaptiveHorizontalPadding
import com.neekhar.pccontrol.feature.auth.AuthSessionState
import com.neekhar.pccontrol.feature.watch.downloads.WatchDownloadProfile
import com.neekhar.pccontrol.feature.watch.downloads.WatchOfflineHelpers

/**
 * Account & Watch Settings tab:
 * - Signed-in user identity + Sign Out / Switch Account
 * - Jellyfin Quick Connect (authorize a TV / projector / browser by code)
 * - Tailscale / Cloudflare transport status & server URL config (with 1-tap Tailscale auto-sync)
 * - Offline download quality preference
 * - Appearance (Dark / Light / System)
 * - Push notification status (`app = "watch"`)
 * - Standalone Watch App Updates (`GET /pc/api/watch/info` + `watch-v*` / `neekhar-watch.apk`)
 */
@Composable
fun WatchAccountScreen(
    viewModel: WatchAccountViewModel,
    authSession: AuthSessionState,
    onOpenConnectionSettings: () -> Unit,
    onOpenSignIn: () -> Unit,
    onOpenQuickConnect: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val colors = PcTheme.colors
    val type = PcTheme.type
    val listState = rememberLazyListState()
    val windowInfo = LocalPcWindowInfo.current
    val isDesktop = windowInfo.isDesktopLayout
    val sidePad = rememberAdaptiveHorizontalPadding(
        maxWidth = if (isDesktop) 1140.dp else 760.dp,
        wideContent = isDesktop,
    )

    var confirmSignOut by remember { mutableStateOf(false) }

    LifecycleResumeEffect(viewModel) {
        viewModel.onScreenResume()
        onPauseOrDispose { }
    }

    val shortHost = PcFormat.shortHostname(state.serverHost)
    val (statusText, statusTone) = when {
        state.connectionTesting -> "Checking connection…" to PcTone.Warn
        !state.connectionError.isNullOrBlank() && state.serverHost.isNullOrBlank() ->
            "Offline · ${state.activeTransport.label}" to PcTone.Bad
        shortHost.isNotEmpty() -> "$shortHost · ${state.activeTransport.label}" to PcTone.Ok
        else -> state.activeTransport.label to PcTone.Dim
    }

    val accountSection: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PcSectionLabel(label = "Account")
            PcCard {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = authSession.displayName.ifBlank {
                                    authSession.username.ifBlank { "Signed in" }
                                },
                                color = colors.text,
                                style = type.collapsedTitle,
                            )
                            val handle = buildList {
                                if (authSession.username.isNotBlank()) add("@${authSession.username}")
                                if (authSession.jellyfinUser.isNotBlank()) add("Jellyfin: ${authSession.jellyfinUser}")
                            }.joinToString(" · ")
                            if (handle.isNotEmpty()) {
                                Text(
                                    text = handle,
                                    color = colors.textDim,
                                    style = type.caption,
                                )
                            }
                        }
                        PcPill(
                            label = if (authSession.isAdmin) "Admin" else "Member",
                            tone = if (authSession.isAdmin) PcTone.Accent else PcTone.Dim,
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PcButton(
                            label = "Switch account",
                            icon = Icons.Rounded.Person,
                            variant = PcButtonVariant.Subtle,
                            compact = true,
                            onClick = onOpenSignIn,
                            modifier = Modifier.weight(1f),
                        )
                        if (authSession.isUserSession) {
                            PcButton(
                                label = "Sign out",
                                icon = Icons.AutoMirrored.Rounded.ExitToApp,
                                variant = PcButtonVariant.Danger,
                                compact = true,
                                busy = state.signingOut,
                                onClick = { confirmSignOut = true },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }
    }

    val connectionSection: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PcSectionLabel(
                label = "Connection",
                trailing = {
                    PcPill(
                        label = state.activeTransport.label,
                        tone = if (state.connectionError.isNullOrBlank()) PcTone.Ok else PcTone.Warn,
                        showDot = true,
                    )
                },
            )
            PcListCard {
                PcListRow(
                    title = "Server & transport",
                    subtitle = when {
                        state.activeTransport == ApiTransport.TAILSCALE -> state.savedServerUrl
                        else -> state.savedApiUrl
                    },
                    icon = Icons.Rounded.Settings,
                    onClick = onOpenConnectionSettings,
                    showDivider = authSession.isAdmin,
                )
                if (authSession.isAdmin) {
                    PcListRow(
                        title = "Sync public API from Tailscale",
                        subtitle = state.publicApiNotice ?: "Auto-fill Cloudflare URL & tokens over Tailscale",
                        icon = Icons.Rounded.Refresh,
                        showChevron = false,
                        showDivider = false,
                        onClick = { viewModel.syncPublicApiFromTailscale() },
                    )
                }
            }
            state.publicApiError?.takeIf { it.isNotBlank() }?.let { err ->
                PcErrorBanner(message = err)
            }
        }
    }

    val devicesSection: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PcSectionLabel(label = "Devices")
            PcListCard {
                PcListRow(
                    title = "Quick Connect",
                    subtitle = "Sign in a TV, projector or browser with its code",
                    icon = Icons.Rounded.Devices,
                    onClick = onOpenQuickConnect,
                    showDivider = false,
                )
            }
        }
    }

    val downloadsSection: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PcSectionLabel(label = "Offline download quality")
            PcCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    PcSegmentedControl(
                        options = listOf(
                            PcSegmentOption(WatchDownloadProfile.P1080, "1080p"),
                            PcSegmentOption(WatchDownloadProfile.P720, "720p"),
                            PcSegmentOption(WatchDownloadProfile.ORIGINAL, "Original"),
                        ),
                        selected = state.downloadProfile,
                        onSelect = viewModel::setDownloadProfile,
                    )
                    Text(
                        text = "${state.downloadProfile.label} · ${state.downloadProfile.subtitle}",
                        color = colors.textDim,
                        style = type.caption.tabular(),
                    )
                }
            }
        }
    }

    val appearanceSection: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PcSectionLabel(label = "Appearance")
            PcCard {
                PcSegmentedControl(
                    options = listOf(
                        PcSegmentOption(ThemeMode.Dark, "Dark", Icons.Rounded.Bedtime),
                        PcSegmentOption(ThemeMode.Light, "Light", Icons.Rounded.WbSunny),
                        PcSegmentOption(ThemeMode.System, "System", Icons.Rounded.Smartphone),
                    ),
                    selected = state.themeMode,
                    onSelect = viewModel::setThemeMode,
                )
            }
        }
    }

    val pushSection: @Composable () -> Unit = {
        val push = state.pushStatus
        val (pushLabel, pushTone) = when {
            !push.available -> "Unavailable" to PcTone.Faint
            !push.notificationsEnabled -> "Muted in Android" to PcTone.Warn
            authSession.isMember -> "Admin only" to PcTone.Dim
            state.pushServerRegistered == true -> "Registered" to PcTone.Ok
            !push.token.isNullOrBlank() -> "Token ready" to PcTone.Dim
            !push.error.isNullOrBlank() -> "Error" to PcTone.Bad
            else -> "Not registered" to PcTone.Warn
        }
        val pushSubtitle = when {
            !push.available -> "Firebase config is not bundled in this build."
            !push.notificationsEnabled -> "Enable notifications in Android Settings to receive Watch alerts."
            authSession.isMember -> "Server push registration is currently enabled for admin sessions."
            state.pushServerRegistered == true -> "Registered as Watch app (app = watch)."
            !push.error.isNullOrBlank() -> push.error.orEmpty()
            else -> "Register this device for Watch, SyncPlay, and media alerts."
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PcSectionLabel(
                label = "Push notifications",
                trailing = { PcPill(label = pushLabel, tone = pushTone, showDot = true) },
            )
            PcCard {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = pushSubtitle,
                        color = colors.textDim,
                        style = type.caption,
                    )
                    push.token?.takeIf { it.isNotBlank() }?.let { tok ->
                        PcKeyValueRow(
                            key = "FCM token",
                            value = "${tok.take(16)}…",
                            mono = true,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (push.available && authSession.isAdmin) {
                            PcButton(
                                label = if (state.pushServerRegistered == true) "Re-register" else "Register push",
                                icon = Icons.Rounded.Notifications,
                                variant = PcButtonVariant.Subtle,
                                busy = state.pushBusy,
                                compact = true,
                                onClick = viewModel::retryPushRegistration,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        PcButton(
                            label = "Android settings",
                            icon = Icons.Rounded.Settings,
                            variant = PcButtonVariant.Subtle,
                            compact = true,
                            onClick = viewModel::openNotificationSettings,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }

    val updatesSection: @Composable () -> Unit = {
        val updateState = state.apkUpdateState
        val isBusy = ApkUpdateLogic.isDownloadBusy(updateState)
        val hasUpdate = state.hasNewerApk || updateState is ApkUpdateState.UpdateAvailable || updateState is ApkUpdateState.ReadyToInstall
        val installedLabel = if (state.currentVersionName.isNotBlank()) {
            "v${state.currentVersionName} (${state.currentVersionCode})"
        } else {
            "—"
        }

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PcSectionLabel(
                label = "App updates",
                trailing = {
                    when {
                        hasUpdate -> PcPill(
                            label = "Update available",
                            tone = PcTone.Accent,
                            showDot = true,
                        )
                        state.updateCheckedOnce && state.updateError.isNullOrBlank() -> PcPill(
                            label = "Up to date",
                            tone = PcTone.Ok,
                        )
                    }
                },
            )
            PcCard {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    PcKeyValueRow(key = "Installed", value = installedLabel)
                    state.latestRelease?.let { rel ->
                        val latestLabel = if (rel.versionCode > 0) {
                            "v${rel.versionName} (${rel.versionCode})"
                        } else {
                            "v${rel.versionName}"
                        }
                        PcKeyValueRow(key = "Latest Watch release", value = latestLabel)
                        if (rel.size > 0L) {
                            PcKeyValueRow(key = "APK size", value = WatchOfflineHelpers.formatBytes(rel.size))
                        }
                        val notes = rel.releaseNotes?.takeIf { it.isNotBlank() }
                        if (notes != null && hasUpdate) {
                            Text(
                                text = notes,
                                color = colors.textDim,
                                style = type.caption,
                            )
                        }
                    }

                    when (updateState) {
                        is ApkUpdateState.Downloading -> {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = "Downloading neekhar-watch.apk…",
                                        color = colors.textDim,
                                        style = type.caption,
                                    )
                                    Text(
                                        text = "${(updateState.progress * 100).toInt()}%",
                                        color = colors.accent,
                                        style = type.caption.tabular().copy(fontWeight = FontWeight.SemiBold),
                                    )
                                }
                                PcProgressBar(progress = updateState.progress, color = colors.accent)
                            }
                        }
                        is ApkUpdateState.Verifying -> {
                            Text(
                                text = "Verifying SHA-256 signature…",
                                color = colors.textDim,
                                style = type.caption,
                            )
                        }
                        is ApkUpdateState.Error -> {
                            PcErrorBanner(message = updateState.message)
                        }
                        else -> Unit
                    }

                    state.updateError?.takeIf { it.isNotBlank() && updateState !is ApkUpdateState.Error }?.let { err ->
                        PcErrorBanner(message = err, tone = PcTone.Warn)
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PcButton(
                            label = "Check for updates",
                            icon = Icons.Rounded.Refresh,
                            variant = if (hasUpdate) PcButtonVariant.Subtle else PcButtonVariant.Primary,
                            busy = state.updateChecking,
                            enabled = !isBusy,
                            compact = true,
                            onClick = viewModel::checkForUpdates,
                            modifier = Modifier.weight(1f),
                        )
                        if (hasUpdate) {
                            PcButton(
                                label = if (updateState is ApkUpdateState.ReadyToInstall) "Install APK" else "Download & install",
                                icon = Icons.Rounded.CloudDownload,
                                variant = PcButtonVariant.Primary,
                                busy = isBusy,
                                compact = true,
                                onClick = viewModel::installLatestApk,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }
    }

    PcScaffold(
        modifier = modifier,
        title = "Account",
        statusText = statusText,
        statusTone = statusTone,
        showStatusDot = true,
        listState = listState,
        applyNavigationBarPadding = false,
    ) { innerPadding ->
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = sidePad,
                end = sidePad,
                top = innerPadding.calculateTopPadding(),
                bottom = 32.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(22.dp),
        ) {
            if (isDesktop) {
                item(key = "desktop_account_grid") {
                    PcDesktopTwoColumnRow(
                        horizontalGap = 24.dp,
                        verticalGap = 22.dp,
                        left = {
                            accountSection()
                            devicesSection()
                            connectionSection()
                            downloadsSection()
                        },
                        right = {
                            updatesSection()
                            pushSection()
                            appearanceSection()
                        },
                    )
                }
            } else {
                item(key = "sec_account") { accountSection() }
                item(key = "sec_devices") { devicesSection() }
                item(key = "sec_connection") { connectionSection() }
                item(key = "sec_downloads") { downloadsSection() }
                item(key = "sec_updates") { updatesSection() }
                item(key = "sec_push") { pushSection() }
                item(key = "sec_appearance") { appearanceSection() }
            }
        }
    }

    if (confirmSignOut) {
        PcConfirmDialog(
            title = "Sign out",
            message = "Sign out of Watch on this device? Offline downloads stay saved until removed.",
            confirmLabel = "Sign out",
            dismissLabel = "Cancel",
            confirmVariant = PcButtonVariant.Danger,
            confirmBusy = state.signingOut,
            onConfirm = {
                viewModel.signOut { confirmSignOut = false }
            },
            onDismiss = {
                if (!state.signingOut) confirmSignOut = false
            },
        )
    }
}

/**
 * Server & Transport configuration screen for Watch, usable both pre-auth (from [AuthScreen])
 * and post-auth (from [WatchAccountScreen]). Supports one-tap Tailscale `/pc/api/public-config`
 * auto-sync as well as manual Tailscale and Cloudflare Public API fields.
 */
@Composable
fun WatchConnectionScreen(
    viewModel: WatchAccountViewModel,
    onBack: () -> Unit,
    onAuthenticated: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val colors = PcTheme.colors
    val type = PcTheme.type
    val listState = rememberLazyListState()
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val windowInfo = LocalPcWindowInfo.current
    val isDesktop = windowInfo.isDesktopLayout
    val sidePad = rememberAdaptiveHorizontalPadding(
        maxWidth = if (isDesktop) 1140.dp else 760.dp,
        wideContent = isDesktop,
    )

    val shortHost = PcFormat.shortHostname(state.serverHost)
    val (statusText, statusTone) = when {
        state.connectionTesting -> "Checking connection…" to PcTone.Warn
        !state.connectionError.isNullOrBlank() && shortHost.isEmpty() ->
            "Offline · ${state.activeTransport.label}" to PcTone.Bad
        shortHost.isNotEmpty() -> "$shortHost · ${state.activeTransport.label}" to PcTone.Ok
        else -> state.activeTransport.label to PcTone.Dim
    }

    val publicApiSection: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PcSectionLabel(
                label = "Public API (Cloudflare)",
                trailing = {
                    PcPill(
                        label = state.activeTransport.label,
                        tone = if (state.activeTransport == ApiTransport.CLOUDFLARE || shortHost.isNotEmpty()) {
                            PcTone.Ok
                        } else {
                            PcTone.Dim
                        },
                        showDot = true,
                    )
                },
            )
            PcCard {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(text = "API URL", color = colors.textDim, style = type.caption)
                        PcCompactTextField(
                            value = state.apiUrlInput,
                            onValueChange = viewModel::onApiUrlChange,
                            placeholder = "https://api.neekhar.dev",
                            mono = true,
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Uri,
                                autoCorrectEnabled = false,
                            ),
                        )
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(text = "API Bearer token (admin)", color = colors.textDim, style = type.caption)
                        PcCompactTextField(
                            value = state.apiTokenInput,
                            onValueChange = viewModel::onApiTokenChange,
                            placeholder = "Optional for member login",
                            mono = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Password,
                                autoCorrectEnabled = false,
                            ),
                        )
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(text = "CF Access Client ID", color = colors.textDim, style = type.caption)
                        PcCompactTextField(
                            value = state.cfAccessClientIdInput,
                            onValueChange = viewModel::onCfAccessClientIdChange,
                            placeholder = "Cloudflare Access service token ID",
                            mono = true,
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Ascii,
                                autoCorrectEnabled = false,
                            ),
                        )
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(text = "CF Access Client Secret", color = colors.textDim, style = type.caption)
                        PcCompactTextField(
                            value = state.cfAccessClientSecretInput,
                            onValueChange = viewModel::onCfAccessClientSecretChange,
                            placeholder = "Cloudflare Access service token secret",
                            mono = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Password,
                                autoCorrectEnabled = false,
                            ),
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PcButton(
                            label = "Sync from Tailscale",
                            variant = PcButtonVariant.Subtle,
                            busy = state.publicApiSyncing,
                            enabled = !state.publicApiTesting,
                            onClick = { viewModel.syncPublicApiFromTailscale(onAuthenticated = onAuthenticated) },
                            modifier = Modifier.weight(1f),
                        )
                        PcButton(
                            label = "Test API",
                            variant = PcButtonVariant.Subtle,
                            busy = state.publicApiTesting,
                            enabled = !state.publicApiSyncing,
                            onClick = viewModel::testPublicApi,
                            modifier = Modifier.weight(1f),
                        )
                    }

                    state.publicApiNotice?.takeIf { it.isNotBlank() }?.let { notice ->
                        Text(
                            text = notice,
                            color = colors.ok,
                            style = type.caption.tabular(),
                        )
                    }
                    state.publicApiError?.takeIf { it.isNotBlank() }?.let { err ->
                        PcErrorBanner(message = err)
                    }
                }
            }
        }
    }

    val tailscaleSection: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PcSectionLabel(label = "Tailscale server")
            PcCard {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(text = "Server URL (tailnet)", color = colors.textDim, style = type.caption)
                        PcCompactTextField(
                            value = state.serverUrlInput,
                            onValueChange = viewModel::onServerUrlChange,
                            placeholder = "https://ayushlive-hp-pavilion.tail65e4a4.ts.net",
                            mono = true,
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Uri,
                                autoCorrectEnabled = false,
                            ),
                        )
                        Text(
                            text = "Used automatically on Tailscale VPN for direct LAN/tailnet streaming and offline downloads.",
                            color = colors.textFaint,
                            style = type.micro,
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PcButton(
                            label = "Test",
                            variant = PcButtonVariant.Subtle,
                            busy = state.connectionTesting,
                            onClick = viewModel::testConnection,
                            modifier = Modifier.weight(1f),
                        )
                        PcButton(
                            label = "Save",
                            variant = PcButtonVariant.Primary,
                            enabled = state.connectionDirty,
                            onClick = { viewModel.saveConnection(onAuthRefreshed = onAuthenticated) },
                            modifier = Modifier.weight(1f),
                        )
                    }

                    state.connectionError?.takeIf { it.isNotBlank() }?.let { err ->
                        PcErrorBanner(message = err)
                    }
                }
            }
        }
    }

    PcScaffold(
        modifier = modifier,
        title = "Server & transport",
        statusText = statusText,
        statusTone = statusTone,
        showStatusDot = true,
        onBack = onBack,
        listState = listState,
        applyNavigationBarPadding = false,
    ) { innerPadding ->
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = sidePad,
                end = sidePad,
                top = innerPadding.calculateTopPadding(),
                bottom = 28.dp + navBottom,
            ),
            verticalArrangement = Arrangement.spacedBy(22.dp),
        ) {
            if (isDesktop) {
                item(key = "desktop_conn_grid") {
                    PcDesktopTwoColumnRow(
                        horizontalGap = 24.dp,
                        verticalGap = 22.dp,
                        left = { publicApiSection() },
                        right = { tailscaleSection() },
                    )
                }
            } else {
                item(key = "sec_public_api") { publicApiSection() }
                item(key = "sec_tailscale") { tailscaleSection() }
            }
            item(key = "conn_bottom_pad") {
                Spacer(modifier = Modifier.height(8.dp))
            }
        }
    }
}
