package com.neekhar.pccontrol.feature.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Group
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PhonelinkLock
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.SwitchAccount
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.neekhar.pccontrol.core.network.ApiResult
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.MonoTextStyle
import com.neekhar.pccontrol.core.ui.PcBottomSheet
import com.neekhar.pccontrol.core.ui.PcButton
import com.neekhar.pccontrol.core.ui.PcButtonVariant
import com.neekhar.pccontrol.core.ui.PcCompactTextField
import com.neekhar.pccontrol.core.ui.PcConfirmDialog
import com.neekhar.pccontrol.core.ui.PcErrorBanner
import com.neekhar.pccontrol.core.ui.PcIconButton
import com.neekhar.pccontrol.core.ui.PcListCard
import com.neekhar.pccontrol.core.ui.PcListRow
import com.neekhar.pccontrol.core.ui.PcPill
import com.neekhar.pccontrol.core.ui.PcSectionLabel
import com.neekhar.pccontrol.core.ui.PcSwitch
import com.neekhar.pccontrol.core.ui.PcTone
import com.neekhar.pccontrol.feature.auth.AuthSessionManager
import com.neekhar.pccontrol.feature.auth.AuthSessionState
import com.neekhar.pccontrol.feature.auth.CreateInviteResponse
import com.neekhar.pccontrol.feature.auth.ManagedUserInfo
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

@Composable
internal fun AccountSection(
    authSession: AuthSessionState,
    authSessionManager: AuthSessionManager,
    onOpenSignIn: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var showChangePasswordSheet by remember { mutableStateOf(false) }
    var showSignOutConfirm by remember { mutableStateOf(false) }
    var signingOut by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<String?>(null) }

    val roleLabel = if (authSession.isAdmin) "Admin" else "Member"
    val authModeLabel = when (authSession.authMode.lowercase()) {
        "user_session" -> "Password session"
        "tailscale" -> "Tailscale"
        "api_token" -> "API token"
        "local" -> "Local"
        else -> null
    }
    val subtitle = buildList {
        if (authSession.username.isNotBlank()) add("@${authSession.username}")
        add(roleLabel)
        if (!authModeLabel.isNullOrBlank()) add(authModeLabel)
    }.joinToString(" · ")

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PcSectionLabel(label = "Account")
        PcListCard {
            PcListRow(
                icon = Icons.Rounded.Person,
                title = authSession.displayName.ifBlank { authSession.username.ifBlank { "Signed in" } },
                subtitle = subtitle,
                showChevron = false,
                showDivider = true,
            )
            PcListRow(
                icon = Icons.Rounded.Key,
                title = "Change password",
                subtitle = feedback ?: if (authSession.isAdmin) {
                    "Set or update your password for web & mobile sign-in"
                } else {
                    "Update your account password"
                },
                showChevron = true,
                showDivider = true,
                onClick = {
                    feedback = null
                    showChangePasswordSheet = true
                },
            )
            if (authSession.isMember || authSession.isUserSession) {
                PcListRow(
                    icon = Icons.AutoMirrored.Rounded.Logout,
                    title = "Sign out",
                    subtitle = "Clears this device's session",
                    danger = true,
                    showChevron = false,
                    showDivider = false,
                    onClick = { showSignOutConfirm = true },
                )
            } else {
                PcListRow(
                    icon = Icons.Rounded.SwitchAccount,
                    title = "Sign in as another user",
                    subtitle = "Use username + password or an invite code",
                    showChevron = true,
                    showDivider = false,
                    onClick = onOpenSignIn,
                )
            }
        }
    }

    if (showChangePasswordSheet) {
        ChangePasswordSheet(
            requireCurrentPassword = authSession.isMember,
            authSessionManager = authSessionManager,
            onSuccess = {
                showChangePasswordSheet = false
                feedback = "Password updated."
            },
            onDismiss = { showChangePasswordSheet = false },
        )
    }

    if (showSignOutConfirm) {
        PcConfirmDialog(
            title = "Sign out?",
            message = "You'll need your username and password (or a new invite) to sign back in on this device.",
            confirmLabel = "Sign out",
            dismissLabel = "Cancel",
            confirmVariant = PcButtonVariant.Danger,
            confirmBusy = signingOut,
            onConfirm = {
                signingOut = true
                scope.launch {
                    authSessionManager.logout()
                    signingOut = false
                    showSignOutConfirm = false
                }
            },
            onDismiss = { if (!signingOut) showSignOutConfirm = false },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SharedAccessSection(
    authSessionManager: AuthSessionManager,
    refreshNonce: Int,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var users by remember { mutableStateOf<List<ManagedUserInfo>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var busyUsername by remember { mutableStateOf<String?>(null) }
    var createdInvite by remember { mutableStateOf<CreateInviteResponse?>(null) }
    var pendingRevokeUser by remember { mutableStateOf<ManagedUserInfo?>(null) }

    fun reload() {
        scope.launch {
            loading = true
            when (val res = authSessionManager.listManagedUsers()) {
                is ApiResult.Success -> {
                    users = res.data.filterNot { it.role.equals("admin", ignoreCase = true) }
                    loading = false
                    error = null
                }
                is ApiResult.Error -> {
                    loading = false
                    error = res.message.ifBlank { "Couldn't load shared users." }
                }
            }
        }
    }

    LaunchedEffect(refreshNonce) {
        reload()
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PcSectionLabel(label = "Shared access")
        PcListCard {
            if (loading && users.isEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = colors.accent,
                    )
                    Text(
                        text = "Loading users…",
                        color = colors.textDim,
                        style = type.body,
                    )
                }
            } else if (!error.isNullOrBlank() && users.isEmpty()) {
                Box(modifier = Modifier.padding(14.dp)) {
                    PcErrorBanner(
                        title = "Shared access",
                        message = error,
                        actionLabel = "Retry",
                        onAction = ::reload,
                    )
                }
            } else if (users.isEmpty()) {
                PcListRow(
                    icon = Icons.Rounded.Group,
                    title = "No shared users",
                    subtitle = "Configured member accounts appear here",
                    showChevron = false,
                    showDivider = false,
                )
            } else {
                if (!error.isNullOrBlank()) {
                    Box(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                        PcErrorBanner(message = error)
                    }
                }
                if (!notice.isNullOrBlank()) {
                    Box(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                        PcErrorBanner(message = notice, tone = PcTone.Ok)
                    }
                }
                users.forEachIndexed { idx, user ->
                    if (idx > 0) {
                        HorizontalDivider(
                            modifier = Modifier.padding(start = 16.dp),
                            color = colors.hairline,
                            thickness = 0.5.dp,
                        )
                    }
                    val isBusy = busyUsername == user.username
                    val statusPill = when {
                        !user.enabled -> "Disabled" to PcTone.Bad
                        user.activeSessions > 0 -> "${user.activeSessions} active" to PcTone.Ok
                        user.activeInvites > 0 -> "Invite pending" to PcTone.Warn
                        user.hasPassword -> "Ready" to PcTone.Dim
                        else -> "Not set up" to PcTone.Dim
                    }
                    val detailLine = buildList {
                        add("Jobs (${user.jobProfile.ifBlank { user.username }})")
                        add("Watch (${user.jellyfinUser.ifBlank { user.username }})")
                        add("Downloads RO")
                        add("TV Remote")
                    }.joinToString(" · ")

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Group,
                                contentDescription = null,
                                tint = if (user.enabled) colors.textDim else colors.bad,
                                modifier = Modifier.size(20.dp),
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = user.displayName.ifBlank { user.username },
                                        color = colors.text,
                                        style = type.cardTitle,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    PcPill(label = statusPill.first, tone = statusPill.second)
                                }
                                Text(
                                    text = detailLine,
                                    color = colors.textFaint,
                                    style = type.caption,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            PcSwitch(
                                checked = user.enabled,
                                enabled = !isBusy,
                                onCheckedChange = { nextEnabled ->
                                    busyUsername = user.username
                                    error = null
                                    notice = null
                                    scope.launch {
                                        when (val res = authSessionManager.setUserEnabled(user.username, nextEnabled)) {
                                            is ApiResult.Success -> {
                                                notice = if (nextEnabled) {
                                                    "${user.displayName} enabled."
                                                } else {
                                                    "${user.displayName} disabled."
                                                }
                                                reload()
                                            }
                                            is ApiResult.Error -> {
                                                error = res.message
                                            }
                                        }
                                        busyUsername = null
                                    }
                                },
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            PcButton(
                                label = "Generate invite",
                                icon = Icons.Rounded.Link,
                                variant = PcButtonVariant.Primary,
                                busy = isBusy,
                                enabled = user.enabled && !isBusy,
                                compact = true,
                                onClick = {
                                    busyUsername = user.username
                                    error = null
                                    notice = null
                                    scope.launch {
                                        when (val res = authSessionManager.createInvite(user.username, ttlHours = 48)) {
                                            is ApiResult.Success -> {
                                                createdInvite = res.data
                                                copyToClipboard(
                                                    context = context,
                                                    label = "PC Control invite",
                                                    value = res.data.androidDeepLink.ifBlank { res.data.webUrl },
                                                )
                                                notice = "Invite created & copied."
                                                reload()
                                            }
                                            is ApiResult.Error -> {
                                                error = res.message
                                            }
                                        }
                                        busyUsername = null
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            )
                            PcButton(
                                label = "Revoke sessions",
                                icon = Icons.Rounded.PhonelinkLock,
                                variant = PcButtonVariant.Danger,
                                enabled = !isBusy,
                                compact = true,
                                onClick = { pendingRevokeUser = user },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }
    }

    createdInvite?.let { invite ->
        InviteCreatedSheet(
            invite = invite,
            onCopy = { label, text ->
                copyToClipboard(context, label, text)
                notice = "Copied $label."
            },
            onShare = { text ->
                runCatching {
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        this.type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, text)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(Intent.createChooser(shareIntent, "Share PC Control invite"))
                }
            },
            onDismiss = { createdInvite = null },
        )
    }

    pendingRevokeUser?.let { target ->
        val revoking = busyUsername == target.username
        PcConfirmDialog(
            title = "Revoke all sessions for ${target.displayName}?",
            message = "Immediately signs ${target.displayName} out of every web browser and Android device.",
            confirmLabel = "Revoke all",
            dismissLabel = "Cancel",
            confirmVariant = PcButtonVariant.Danger,
            confirmBusy = revoking,
            onConfirm = {
                busyUsername = target.username
                error = null
                notice = null
                scope.launch {
                    when (val res = authSessionManager.revokeUserSessions(target.username)) {
                        is ApiResult.Success -> {
                            val n = res.data.revokedCount
                            notice = if (n == 0) {
                                "No active sessions to revoke."
                            } else {
                                "Revoked $n ${if (n == 1) "session" else "sessions"} for ${target.displayName}."
                            }
                            reload()
                        }
                        is ApiResult.Error -> {
                            error = res.message
                        }
                    }
                    busyUsername = null
                    pendingRevokeUser = null
                }
            },
            onDismiss = { if (!revoking) pendingRevokeUser = null },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun InviteCreatedSheet(
    invite: CreateInviteResponse,
    onCopy: (label: String, text: String) -> Unit,
    onShare: (text: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val expiryText = remember(invite.expiresAt) {
        invite.expiresAt?.let {
            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it * 1000L))
        }
    }
    var copiedFeedback by remember { mutableStateOf<String?>(null) }

    val shareText = buildString {
        append("PC Control invite for ${invite.displayName.ifBlank { invite.username }}\n\n")
        if (invite.androidDeepLink.isNotBlank()) {
            append("Android app link:\n${invite.androidDeepLink}\n\n")
        }
        if (invite.webUrl.isNotBlank()) {
            append("Web link:\n${invite.webUrl}")
        }
    }

    PcBottomSheet(
        onDismissRequest = onDismiss,
        title = "Invite for ${invite.displayName.ifBlank { invite.username }}",
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = buildString {
                    append("Single-use invite link. Never includes your admin token.")
                    if (expiryText != null) append(" Expires $expiryText.")
                },
                color = colors.textDim,
                style = type.caption,
            )

            if (!copiedFeedback.isNullOrBlank()) {
                PcErrorBanner(message = copiedFeedback, tone = PcTone.Ok)
            }

            if (invite.androidDeepLink.isNotBlank()) {
                InviteCopyBlock(
                    label = "Android 1-tap invite link",
                    value = invite.androidDeepLink,
                    onCopy = {
                        onCopy("Android invite link", invite.androidDeepLink)
                        copiedFeedback = "Android invite link copied."
                    },
                )
            }

            if (invite.webUrl.isNotBlank()) {
                InviteCopyBlock(
                    label = "Web invite link",
                    value = invite.webUrl,
                    onCopy = {
                        onCopy("Web invite link", invite.webUrl)
                        copiedFeedback = "Web invite link copied."
                    },
                )
            }

            if (invite.androidInviteBundle.isNotBlank()) {
                InviteCopyBlock(
                    label = "Android invite bundle (paste in app)",
                    value = invite.androidInviteBundle,
                    onCopy = {
                        onCopy("Android invite bundle", invite.androidInviteBundle)
                        copiedFeedback = "Android invite bundle copied."
                    },
                )
            }

            Spacer(modifier = Modifier.height(2.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PcButton(
                    label = "Share invite",
                    icon = Icons.Rounded.Share,
                    variant = PcButtonVariant.Primary,
                    onClick = { onShare(shareText) },
                    modifier = Modifier.weight(1f),
                )
                PcButton(
                    label = "Done",
                    variant = PcButtonVariant.Subtle,
                    onClick = onDismiss,
                    modifier = Modifier.weight(0.7f),
                )
            }
        }
    }
}

@Composable
private fun InviteCopyBlock(
    label: String,
    value: String,
    onCopy: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(colors.surfaceRaised)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = label,
                color = colors.textDim,
                style = type.label,
            )
            PcButton(
                label = "Copy",
                icon = Icons.Rounded.ContentCopy,
                variant = PcButtonVariant.Ghost,
                compact = true,
                onClick = onCopy,
            )
        }
        Text(
            text = value,
            color = colors.text,
            style = MonoTextStyle,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChangePasswordSheet(
    requireCurrentPassword: Boolean,
    authSessionManager: AuthSessionManager,
    onSuccess: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val scope = rememberCoroutineScope()

    var currentPassword by remember { mutableStateOf("") }
    var newPassword by remember { mutableStateOf("") }
    var confirmPassword by remember { mutableStateOf("") }
    var revokeOthers by remember { mutableStateOf(false) }
    var showPasswords by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun submit() {
        if (busy) return
        if (requireCurrentPassword && currentPassword.isEmpty()) {
            error = "Enter your current password."
            return
        }
        if (newPassword.length < 8) {
            error = "New password must be at least 8 characters."
            return
        }
        if (newPassword != confirmPassword) {
            error = "Passwords do not match."
            return
        }
        busy = true
        error = null
        scope.launch {
            when (
                val res = authSessionManager.changePassword(
                    currentPassword = currentPassword.takeIf { it.isNotEmpty() },
                    newPassword = newPassword,
                    revokeOtherSessions = revokeOthers,
                )
            ) {
                is ApiResult.Success -> {
                    busy = false
                    onSuccess()
                }
                is ApiResult.Error -> {
                    busy = false
                    error = res.message.ifBlank { "Couldn't update password." }
                }
            }
        }
    }

    PcBottomSheet(
        onDismissRequest = { if (!busy) onDismiss() },
        title = "Change password",
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (requireCurrentPassword) "Current password" else "Current password (if already set)",
                    color = colors.textDim,
                    style = type.label,
                )
                PcIconButton(
                    icon = if (showPasswords) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                    contentDescription = if (showPasswords) "Hide passwords" else "Show passwords",
                    tint = colors.textDim,
                    iconSize = 18.dp,
                    visualSize = 32.dp,
                    modifier = Modifier.size(34.dp),
                    onClick = { showPasswords = !showPasswords },
                )
            }
            val transform = if (showPasswords) VisualTransformation.None else PasswordVisualTransformation()
            PcCompactTextField(
                value = currentPassword,
                onValueChange = {
                    currentPassword = it
                    error = null
                },
                placeholder = if (requireCurrentPassword) "Current password" else "Leave blank if setting first time",
                enabled = !busy,
                visualTransformation = transform,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Password,
                    imeAction = ImeAction.Next,
                ),
            )

            Text(
                text = "New password",
                color = colors.textDim,
                style = type.label,
            )
            PcCompactTextField(
                value = newPassword,
                onValueChange = {
                    newPassword = it
                    error = null
                },
                placeholder = "At least 8 characters",
                enabled = !busy,
                visualTransformation = transform,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Password,
                    imeAction = ImeAction.Next,
                ),
            )

            Text(
                text = "Confirm new password",
                color = colors.textDim,
                style = type.label,
            )
            PcCompactTextField(
                value = confirmPassword,
                onValueChange = {
                    confirmPassword = it
                    error = null
                },
                placeholder = "Re-enter new password",
                enabled = !busy,
                visualTransformation = transform,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Password,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { submit() }),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Sign out other devices",
                        color = colors.text,
                        style = type.cardTitle,
                    )
                    Text(
                        text = "Revokes other sessions after password change",
                        color = colors.textFaint,
                        style = type.caption,
                    )
                }
                PcSwitch(
                    checked = revokeOthers,
                    enabled = !busy,
                    onCheckedChange = { revokeOthers = it },
                )
            }

            if (!error.isNullOrBlank()) {
                PcErrorBanner(message = error)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PcButton(
                    label = "Cancel",
                    variant = PcButtonVariant.Subtle,
                    enabled = !busy,
                    onClick = onDismiss,
                    modifier = Modifier.weight(0.7f),
                )
                PcButton(
                    label = "Update password",
                    variant = PcButtonVariant.Primary,
                    busy = busy,
                    enabled = newPassword.length >= 8 && confirmPassword.isNotEmpty() && !busy,
                    onClick = ::submit,
                    modifier = Modifier.weight(1.3f),
                )
            }
        }
    }
}

private fun copyToClipboard(context: Context, label: String, value: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText(label, value))
}
