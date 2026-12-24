package com.neekhar.pccontrol.feature.watch.quickconnect

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.neekhar.pccontrol.core.network.ApiResult
import com.neekhar.pccontrol.core.network.PcApiClient
import com.neekhar.pccontrol.core.theme.PcDimens
import com.neekhar.pccontrol.core.theme.PcTheme
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.PcBottomSheet
import com.neekhar.pccontrol.core.ui.PcButton
import com.neekhar.pccontrol.core.ui.PcButtonVariant
import com.neekhar.pccontrol.core.ui.PcErrorBanner
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

@Serializable
data class QuickConnectAuthorizeRequest(val code: String)

@Serializable
data class QuickConnectAuthorizeResponse(
    val ok: Boolean = false,
    val user: String? = null,
    val error: String? = null,
)

sealed interface QuickConnectResult {
    data class Authorized(val user: String?) : QuickConnectResult
    data class Failed(val message: String) : QuickConnectResult
}

object QuickConnectCode {
    /** Same limit as the server (`QUICK_CONNECT_CODE_MAX_LEN`). */
    const val MAX_LEN = 32

    /** Jellyfin 10.8+ codes are 6 digits. */
    const val TYPICAL_LEN = 6

    /** Keep only letters/digits so pasted "123 456" or "123-456" becomes "123456". */
    fun sanitize(input: String): String =
        input.filter { it.isLetterOrDigit() && it.code < 128 }.take(MAX_LEN)

    fun isSubmittable(code: String): Boolean = sanitize(code).isNotEmpty()

    /** "123456" -> "123 456" for display only. */
    fun grouped(code: String): String =
        if (code.length > 3) code.substring(0, 3) + " " + code.substring(3) else code
}

/** Shows the code as "123 456" while the field value stays "123456". */
internal object QuickConnectGroupingTransformation : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        val raw = text.text
        if (raw.length <= 3) return TransformedText(text, OffsetMapping.Identity)
        return TransformedText(
            AnnotatedString(QuickConnectCode.grouped(raw)),
            object : OffsetMapping {
                override fun originalToTransformed(offset: Int): Int = if (offset <= 3) offset else offset + 1
                override fun transformedToOriginal(offset: Int): Int =
                    (if (offset <= 3) offset else offset - 1).coerceIn(0, raw.length)
            },
        )
    }
}

class QuickConnectRepository(private val api: PcApiClient) {
    suspend fun authorize(rawCode: String): QuickConnectResult {
        val code = QuickConnectCode.sanitize(rawCode)
        if (code.isEmpty()) return QuickConnectResult.Failed("Enter the code shown on your TV or projector.")
        return when (
            val res = api.postJson<QuickConnectAuthorizeRequest, QuickConnectAuthorizeResponse>(
                "/pc/api/watch/quick-connect/authorize",
                QuickConnectAuthorizeRequest(code = code),
                timeoutMs = 20_000L,
            )
        ) {
            is ApiResult.Success -> if (res.data.ok) {
                QuickConnectResult.Authorized(res.data.user?.takeIf { it.isNotBlank() })
            } else {
                QuickConnectResult.Failed(res.data.error?.takeIf { it.isNotBlank() } ?: "Jellyfin didn't accept that code.")
            }
            is ApiResult.Error -> QuickConnectResult.Failed(res.message.ifBlank { "Couldn't reach the server." })
        }
    }
}

private sealed interface SheetPhase {
    data object Entry : SheetPhase
    data class Done(val user: String?) : SheetPhase
}

/**
 * Bottom sheet that authorizes a Jellyfin client (TV, projector, browser) waiting on a
 * Quick Connect code, signing it in as the current Watch user's Jellyfin account.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QuickConnectSheet(
    repository: QuickConnectRepository,
    onDismiss: () -> Unit,
) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    val focusRequester = remember { FocusRequester() }
    val currentOnDismiss by rememberUpdatedState(onDismiss)

    var code by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var phase by remember { mutableStateOf<SheetPhase>(SheetPhase.Entry) }
    var focused by remember { mutableStateOf(false) }

    fun submit() {
        if (busy || !QuickConnectCode.isSubmittable(code)) return
        busy = true
        error = null
        scope.launch {
            when (val result = repository.authorize(code)) {
                is QuickConnectResult.Authorized -> {
                    keyboard?.hide()
                    phase = SheetPhase.Done(result.user)
                }
                is QuickConnectResult.Failed -> error = result.message
            }
            busy = false
        }
    }

    LaunchedEffect(Unit) {
        // Let the sheet finish attaching before requesting focus, or the IME won't open.
        delay(150)
        runCatching { focusRequester.requestFocus() }
        keyboard?.show()
    }

    LaunchedEffect(phase) {
        if (phase is SheetPhase.Done) {
            delay(2_500)
            currentOnDismiss()
        }
    }

    PcBottomSheet(
        onDismissRequest = onDismiss,
        title = "Quick Connect",
    ) {
        AnimatedContent(targetState = phase, label = "quick_connect_phase") { current ->
            when (current) {
                is SheetPhase.Entry -> Column(verticalArrangement = Arrangement.spacedBy(PcDimens.Space4)) {
                    Text(
                        text = "Enter the 6-digit code shown on your TV or projector.",
                        color = colors.textDim,
                        style = type.body,
                    )

                    val shape = RoundedCornerShape(PcDimens.RadiusMd)
                    BasicTextField(
                        value = code,
                        onValueChange = { input ->
                            code = QuickConnectCode.sanitize(input)
                            error = null
                        },
                        enabled = !busy,
                        singleLine = true,
                        textStyle = TextStyle(
                            color = colors.text,
                            fontSize = 34.sp,
                            fontWeight = FontWeight.Medium,
                            letterSpacing = 4.sp,
                            textAlign = TextAlign.Center,
                        ).tabular(),
                        cursorBrush = SolidColor(colors.accent),
                        visualTransformation = QuickConnectGroupingTransformation,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Number,
                            imeAction = ImeAction.Done,
                            autoCorrectEnabled = false,
                        ),
                        keyboardActions = KeyboardActions(onDone = { submit() }),
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(focusRequester)
                            .onFocusChanged { focused = it.isFocused },
                        decorationBox = { inner ->
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .defaultMinSize(minHeight = 72.dp)
                                    .background(colors.surfaceRaised, shape)
                                    .border(
                                        width = if (focused) 1.dp else 0.5.dp,
                                        color = when {
                                            error != null -> colors.bad
                                            focused -> colors.accent
                                            else -> colors.hairline
                                        },
                                        shape = shape,
                                    )
                                    .padding(horizontal = PcDimens.Space4, vertical = PcDimens.Space3),
                            ) {
                                if (code.isEmpty()) {
                                    Text(
                                        text = "000 000",
                                        color = colors.textFaint,
                                        style = TextStyle(
                                            fontSize = 34.sp,
                                            fontWeight = FontWeight.Medium,
                                            letterSpacing = 4.sp,
                                            textAlign = TextAlign.Center,
                                        ).tabular(),
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                                inner()
                            }
                        },
                    )

                    error?.let { PcErrorBanner(message = it) }

                    PcButton(
                        label = if (busy) "Authorizing…" else "Authorize",
                        onClick = { submit() },
                        busy = busy,
                        enabled = QuickConnectCode.isSubmittable(code),
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Text(
                        text = "On the device, choose Quick Connect on the Jellyfin sign-in screen to get a code. " +
                            "It signs in with your Jellyfin account.",
                        color = colors.textFaint,
                        style = type.caption,
                    )
                }

                is SheetPhase.Done -> Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = PcDimens.Space2),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(PcDimens.Space3),
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(56.dp)
                            .background(colors.accentSoft, CircleShape),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = colors.accent,
                            modifier = Modifier.size(28.dp),
                        )
                    }
                    Text(
                        text = "Device authorized",
                        color = colors.text,
                        style = type.cardTitle,
                    )
                    Text(
                        text = current.user?.let { "It's now signed in to Jellyfin as $it." }
                            ?: "It's now signed in to Jellyfin.",
                        color = colors.textDim,
                        style = type.caption,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(modifier = Modifier.height(PcDimens.Space1))
                    Row(modifier = Modifier.fillMaxWidth()) {
                        PcButton(
                            label = "Done",
                            onClick = onDismiss,
                            variant = PcButtonVariant.Subtle,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}
