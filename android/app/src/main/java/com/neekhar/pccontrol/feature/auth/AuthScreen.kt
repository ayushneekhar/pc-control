package com.neekhar.pccontrol.feature.auth

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.neekhar.pccontrol.core.network.ApiResult
import com.neekhar.pccontrol.core.theme.PcDimens
import com.neekhar.pccontrol.core.theme.PcTheme
import com.neekhar.pccontrol.core.ui.PcButton
import com.neekhar.pccontrol.core.ui.PcButtonVariant
import com.neekhar.pccontrol.core.ui.PcCard
import com.neekhar.pccontrol.core.ui.PcCompactTextField
import com.neekhar.pccontrol.core.ui.PcErrorBanner
import com.neekhar.pccontrol.core.ui.PcIconButton
import com.neekhar.pccontrol.core.ui.PcPill
import com.neekhar.pccontrol.core.ui.PcSegmentOption
import com.neekhar.pccontrol.core.ui.PcSegmentedControl
import com.neekhar.pccontrol.core.ui.PcTone
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

private enum class AuthScreenTab {
    SIGN_IN,
    INVITE,
}

@Composable
fun AuthScreen(
    authSessionManager: AuthSessionManager,
    initialInviteInput: String? = null,
    notice: String? = null,
    onAuthenticated: (AuthSessionState) -> Unit = {},
    onOpenConnectionSettings: (() -> Unit)? = null,
    onCancel: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var activeTab by rememberSaveable {
        mutableStateOf(if (!initialInviteInput.isNullOrBlank()) AuthScreenTab.INVITE else AuthScreenTab.SIGN_IN)
    }

    // Sign In state
    var username by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    var showLoginPassword by remember { mutableStateOf(false) }
    var loginBusy by remember { mutableStateOf(false) }
    var retryingConnection by remember { mutableStateOf(false) }
    var loginError by remember { mutableStateOf<String?>(null) }

    // Invite state
    var inviteRawInput by rememberSaveable { mutableStateOf(initialInviteInput.orEmpty()) }
    var parsedInvite by remember { mutableStateOf<ParsedInviteInput?>(null) }
    var inviteInfo by remember { mutableStateOf<InviteInfoResponse?>(null) }
    var inviteChecking by remember { mutableStateOf(false) }
    var inviteError by remember { mutableStateOf<String?>(null) }
    var newPassword by rememberSaveable { mutableStateOf("") }
    var confirmPassword by rememberSaveable { mutableStateOf("") }
    var showInvitePassword by remember { mutableStateOf(false) }
    var redeemBusy by remember { mutableStateOf(false) }

    fun verifyInviteRaw(raw: String) {
        val parsed = InviteParser.parse(raw)
        if (parsed == null) {
            parsedInvite = null
            inviteInfo = null
            inviteError = "Paste a valid invite link, Android invite bundle, or invite code."
            return
        }
        parsedInvite = parsed
        inviteInfo = null
        inviteError = null
        inviteChecking = true
        scope.launch {
            when (val res = authSessionManager.inspectInvite(parsed)) {
                is ApiResult.Success -> {
                    inviteChecking = false
                    if (res.data.valid) {
                        inviteInfo = res.data
                        inviteError = null
                    } else {
                        inviteInfo = null
                        inviteError = inviteReasonMessage(res.data.reason, res.data.error)
                    }
                }
                is ApiResult.Error -> {
                    inviteChecking = false
                    inviteInfo = null
                    inviteError = res.message.ifBlank { "Couldn't verify invite code." }
                }
            }
        }
    }

    LaunchedEffect(initialInviteInput) {
        val incoming = initialInviteInput?.trim().orEmpty()
        if (incoming.isNotEmpty()) {
            activeTab = AuthScreenTab.INVITE
            inviteRawInput = incoming
            verifyInviteRaw(incoming)
        }
    }

    fun submitLogin() {
        if (loginBusy) return
        val u = username.trim()
        if (u.isEmpty() || password.isEmpty()) {
            loginError = "Enter your username and password."
            return
        }
        loginBusy = true
        loginError = null
        scope.launch {
            when (val res = authSessionManager.login(u, password)) {
                is ApiResult.Success -> {
                    loginBusy = false
                    password = ""
                    onAuthenticated(res.data)
                }
                is ApiResult.Error -> {
                    loginBusy = false
                    loginError = res.message.ifBlank { "Sign in failed." }
                }
            }
        }
    }

    fun submitRedeem() {
        if (redeemBusy) return
        val parsed = parsedInvite
        if (parsed == null || inviteInfo?.valid != true) {
            inviteError = "Verify your invite code first."
            return
        }
        if (newPassword.length < 8) {
            inviteError = "Password must be at least 8 characters."
            return
        }
        if (newPassword != confirmPassword) {
            inviteError = "Passwords do not match."
            return
        }
        redeemBusy = true
        inviteError = null
        scope.launch {
            when (val res = authSessionManager.redeemInvite(parsed, newPassword)) {
                is ApiResult.Success -> {
                    redeemBusy = false
                    newPassword = ""
                    confirmPassword = ""
                    onAuthenticated(res.data)
                }
                is ApiResult.Error -> {
                    redeemBusy = false
                    inviteError = res.message.ifBlank { "Couldn't activate your account." }
                }
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(colors.bg)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 460.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = PcDimens.ScreenPad, vertical = PcDimens.Space6),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Optional back row when opened manually from Settings
            if (onCancel != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PcIconButton(
                        icon = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Back",
                        onClick = onCancel,
                    )
                }
            }

            // Brand header
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(colors.accentSoft),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Lock,
                            contentDescription = null,
                            tint = colors.accent,
                            modifier = Modifier.size(19.dp),
                        )
                    }
                    Column {
                        Text(
                            text = "PC Control",
                            color = colors.text,
                            fontSize = 24.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = if (activeTab == AuthScreenTab.INVITE) {
                                "Activate with an invite link or code"
                            } else {
                                "Sign in with your account"
                            },
                            color = colors.textDim,
                            style = type.caption,
                        )
                    }
                }
            }

            if (!notice.isNullOrBlank()) {
                PcErrorBanner(
                    title = "Session",
                    message = notice,
                    tone = PcTone.Warn,
                )
            }

            PcSegmentedControl(
                options = listOf(
                    PcSegmentOption(AuthScreenTab.SIGN_IN, "Sign in", Icons.Rounded.Person),
                    PcSegmentOption(AuthScreenTab.INVITE, "Invite code", Icons.Rounded.Key),
                ),
                selected = activeTab,
                onSelect = { tab ->
                    activeTab = tab
                    loginError = null
                    inviteError = null
                },
            )

            if (activeTab == AuthScreenTab.SIGN_IN) {
                PcCard {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = "Username",
                                color = colors.textDim,
                                style = type.label,
                            )
                            PcCompactTextField(
                                value = username,
                                onValueChange = {
                                    username = it
                                    loginError = null
                                },
                                placeholder = "amrita",
                                enabled = !loginBusy,
                                keyboardOptions = KeyboardOptions(
                                    capitalization = KeyboardCapitalization.None,
                                    autoCorrectEnabled = false,
                                    keyboardType = KeyboardType.Ascii,
                                    imeAction = ImeAction.Next,
                                ),
                            )
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "Password",
                                    color = colors.textDim,
                                    style = type.label,
                                )
                                PcIconButton(
                                    icon = if (showLoginPassword) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = if (showLoginPassword) "Hide password" else "Show password",
                                    tint = colors.textDim,
                                    iconSize = 18.dp,
                                    visualSize = 32.dp,
                                    modifier = Modifier.size(34.dp),
                                    onClick = { showLoginPassword = !showLoginPassword },
                                )
                            }
                            PcCompactTextField(
                                value = password,
                                onValueChange = {
                                    password = it
                                    loginError = null
                                },
                                placeholder = "Enter your password",
                                enabled = !loginBusy,
                                visualTransformation = if (showLoginPassword) {
                                    VisualTransformation.None
                                } else {
                                    PasswordVisualTransformation()
                                },
                                keyboardOptions = KeyboardOptions(
                                    capitalization = KeyboardCapitalization.None,
                                    autoCorrectEnabled = false,
                                    keyboardType = KeyboardType.Password,
                                    imeAction = ImeAction.Done,
                                ),
                                keyboardActions = KeyboardActions(onDone = { submitLogin() }),
                            )
                        }

                        if (!loginError.isNullOrBlank()) {
                            PcErrorBanner(message = loginError, tone = PcTone.Bad)
                        }

                        PcButton(
                            label = "Sign in",
                            onClick = ::submitLogin,
                            variant = PcButtonVariant.Primary,
                            busy = loginBusy,
                            enabled = username.isNotBlank() && password.isNotEmpty(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            } else {
                // Invite redemption card
                PcCard {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        val validInfo = inviteInfo?.takeIf { it.valid }
                        if (validInfo == null) {
                            Text(
                                text = "Invite link or bundle",
                                color = colors.textDim,
                                style = type.label,
                            )
                            PcCompactTextField(
                                value = inviteRawInput,
                                onValueChange = {
                                    inviteRawInput = it
                                    inviteError = null
                                },
                                placeholder = "Paste invite link, bundle, or code",
                                enabled = !inviteChecking,
                                mono = true,
                                keyboardOptions = KeyboardOptions(
                                    capitalization = KeyboardCapitalization.None,
                                    autoCorrectEnabled = false,
                                    keyboardType = KeyboardType.Uri,
                                    imeAction = ImeAction.Done,
                                ),
                                keyboardActions = KeyboardActions(
                                    onDone = { verifyInviteRaw(inviteRawInput) },
                                ),
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                PcButton(
                                    label = "Paste",
                                    icon = Icons.Rounded.ContentPaste,
                                    variant = PcButtonVariant.Subtle,
                                    enabled = !inviteChecking,
                                    compact = true,
                                    onClick = {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                        val primary = cm?.primaryClip
                                        val clip = if (primary != null && primary.itemCount > 0) {
                                            primary.getItemAt(0)?.coerceToText(context)?.toString()?.trim()
                                        } else {
                                            null
                                        }
                                        if (!clip.isNullOrBlank()) {
                                            inviteRawInput = clip
                                            verifyInviteRaw(clip)
                                        } else {
                                            inviteError = "Clipboard is empty."
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                                PcButton(
                                    label = "Verify invite",
                                    variant = PcButtonVariant.Primary,
                                    busy = inviteChecking,
                                    enabled = inviteRawInput.isNotBlank() && !inviteChecking,
                                    compact = true,
                                    onClick = { verifyInviteRaw(inviteRawInput) },
                                    modifier = Modifier.weight(1.4f),
                                )
                            }

                            if (!inviteError.isNullOrBlank()) {
                                PcErrorBanner(message = inviteError, tone = PcTone.Bad)
                            }
                        } else {
                            val whoName = validInfo.displayName?.takeIf { it.isNotBlank() }
                                ?: validInfo.username?.replaceFirstChar { it.uppercase() }
                                ?: "there"
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = "Welcome, $whoName",
                                        color = colors.text,
                                        fontSize = 18.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = "Set a password (at least 8 characters) to activate your account.",
                                        color = colors.textDim,
                                        style = type.caption,
                                    )
                                }
                                PcPill(label = "Verified", tone = PcTone.Ok)
                            }

                            validInfo.expiresAt?.let { exp ->
                                val expLabel = remember(exp) {
                                    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                                        .format(Date(exp * 1000L))
                                }
                                Text(
                                    text = "Invite valid until $expLabel",
                                    color = colors.textFaint,
                                    style = type.micro,
                                )
                            }

                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = "New password",
                                        color = colors.textDim,
                                        style = type.label,
                                    )
                                    PcIconButton(
                                        icon = if (showInvitePassword) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                        contentDescription = if (showInvitePassword) "Hide password" else "Show password",
                                        tint = colors.textDim,
                                        iconSize = 18.dp,
                                        visualSize = 32.dp,
                                        modifier = Modifier.size(34.dp),
                                        onClick = { showInvitePassword = !showInvitePassword },
                                    )
                                }
                                PcCompactTextField(
                                    value = newPassword,
                                    onValueChange = {
                                        newPassword = it
                                        inviteError = null
                                    },
                                    placeholder = "At least 8 characters",
                                    enabled = !redeemBusy,
                                    visualTransformation = if (showInvitePassword) {
                                        VisualTransformation.None
                                    } else {
                                        PasswordVisualTransformation()
                                    },
                                    keyboardOptions = KeyboardOptions(
                                        capitalization = KeyboardCapitalization.None,
                                        autoCorrectEnabled = false,
                                        keyboardType = KeyboardType.Password,
                                        imeAction = ImeAction.Next,
                                    ),
                                )
                            }

                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = "Confirm password",
                                    color = colors.textDim,
                                    style = type.label,
                                )
                                PcCompactTextField(
                                    value = confirmPassword,
                                    onValueChange = {
                                        confirmPassword = it
                                        inviteError = null
                                    },
                                    placeholder = "Re-enter password",
                                    enabled = !redeemBusy,
                                    visualTransformation = if (showInvitePassword) {
                                        VisualTransformation.None
                                    } else {
                                        PasswordVisualTransformation()
                                    },
                                    keyboardOptions = KeyboardOptions(
                                        capitalization = KeyboardCapitalization.None,
                                        autoCorrectEnabled = false,
                                        keyboardType = KeyboardType.Password,
                                        imeAction = ImeAction.Done,
                                    ),
                                    keyboardActions = KeyboardActions(onDone = { submitRedeem() }),
                                )
                            }

                            if (!inviteError.isNullOrBlank()) {
                                PcErrorBanner(message = inviteError, tone = PcTone.Bad)
                            }

                            PcButton(
                                label = "Activate & sign in",
                                onClick = ::submitRedeem,
                                variant = PcButtonVariant.Primary,
                                busy = redeemBusy,
                                enabled = newPassword.length >= 8 && confirmPassword.isNotEmpty() && !redeemBusy,
                                modifier = Modifier.fillMaxWidth(),
                            )

                            PcButton(
                                label = "Use a different invite",
                                onClick = {
                                    inviteInfo = null
                                    parsedInvite = null
                                    inviteRawInput = ""
                                    newPassword = ""
                                    confirmPassword = ""
                                    inviteError = null
                                },
                                variant = PcButtonVariant.Ghost,
                                compact = true,
                                enabled = !redeemBusy,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }

            // Secondary actions (Tailscale retry / Connection settings)
            Spacer(modifier = Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PcButton(
                    label = "Retry connection",
                    icon = Icons.Rounded.Refresh,
                    variant = PcButtonVariant.Subtle,
                    busy = retryingConnection,
                    compact = true,
                    onClick = {
                        if (retryingConnection) return@PcButton
                        retryingConnection = true
                        loginError = null
                        scope.launch {
                            val next = authSessionManager.refreshSession()
                            retryingConnection = false
                            if (next.isAuthenticated) {
                                onAuthenticated(next)
                            } else {
                                loginError = next.notice ?: "Couldn't connect automatically. Sign in or use an invite."
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
                if (onOpenConnectionSettings != null) {
                    PcButton(
                        label = "Server",
                        icon = Icons.Rounded.Settings,
                        variant = PcButtonVariant.Subtle,
                        compact = true,
                        onClick = onOpenConnectionSettings,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
fun AuthCheckingScreen(modifier: Modifier = Modifier) {
    val colors = PcTheme.colors
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(colors.bg),
        contentAlignment = Alignment.Center,
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(28.dp),
            strokeWidth = 2.5.dp,
            color = colors.accent,
        )
    }
}

private fun inviteReasonMessage(reason: String?, fallbackError: String?): String = when (reason?.lowercase()) {
    "expired" -> "This invite link has expired. Ask Ayush for a new invite."
    "used" -> "This invite link has already been used. Sign in with your username and password instead."
    "revoked" -> "This invite link has been revoked."
    "disabled" -> "This account is currently disabled."
    "invalid", "missing" -> "Invite code not recognized."
    else -> fallbackError?.takeIf { it.isNotBlank() } ?: "This invite code is not valid."
}
