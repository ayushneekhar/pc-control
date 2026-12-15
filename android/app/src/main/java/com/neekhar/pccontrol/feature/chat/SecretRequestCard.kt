package com.neekhar.pccontrol.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.pcHoverHighlight

/**
 * Native card for a T3 `request_secret` prompt (password, email + password, OTP, PIN, API token …).
 *
 * Supports single-secret mode (one masked field) and multi-field mode where `secret=false`
 * fields are plain text and `secret=true` fields are masked with a visibility toggle.
 * Values live only in this card's local state until Save, then go straight to
 * `/pc/api/chat/pending-input/answer`; they never enter the chat list, drafts or the cache.
 */
@Composable
fun SecretRequestCard(
    request: PendingUserRequest,
    submitting: Boolean,
    onSubmitSecret: (request: PendingUserRequest, fieldValues: Map<String, String>?) -> Unit,
    onDismiss: (requestKey: String) -> Unit,
    modifier: Modifier = Modifier,
    pendingCount: Int = 1,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val uriHandler = LocalUriHandler.current

    val fields = request.secretFields
    val fieldValues = remember(request.key) { mutableStateMapOf<String, String>() }
    val revealedMap = remember(request.key) { mutableStateMapOf<String, Boolean>() }
    // Drop typed values from memory when the card leaves composition (answered elsewhere, dismissed …).
    DisposableEffect(request.key) {
        onDispose {
            fieldValues.clear()
            revealedMap.clear()
        }
    }

    val canSave = !submitting && PendingInputParser.canSave(fields, fieldValues)
    val singleMode = fields.singleOrNull()?.name == PendingInputParser.SINGLE_SECRET_FIELD

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.surface)
            .border(0.5.dp, colors.hairline, RoundedCornerShape(16.dp)),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 8.dp, top = 11.dp, bottom = 9.dp),
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(colors.accentSoft),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Lock,
                    contentDescription = null,
                    tint = colors.accent,
                    modifier = Modifier.size(14.dp),
                )
            }
            Column(
                verticalArrangement = Arrangement.spacedBy(1.dp),
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = request.title?.takeIf { it.isNotBlank() } ?: "Secret",
                    color = colors.text,
                    style = type.cardTitle.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (request.isChild && !request.threadTitle.isNullOrBlank()) {
                        "${request.threadTitle} · not saved in chat"
                    } else {
                        "Goes to the agent only · not saved in chat"
                    },
                    color = colors.textFaint,
                    style = type.micro,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (pendingCount > 1) {
                Text(
                    text = "+${pendingCount - 1} more",
                    color = colors.textDim,
                    style = type.micro.tabular(),
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(colors.surfaceRaised)
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .pcHoverHighlight(enabled = !submitting)
                    .clickable(enabled = !submitting) { onDismiss(request.key) },
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Hide for now",
                    tint = colors.textDim,
                    modifier = Modifier.size(16.dp),
                )
            }
        }

        HorizontalDivider(thickness = 0.5.dp, color = colors.hairline)

        Column(
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
        ) {
            if (!request.reason.isNullOrBlank()) {
                Text(
                    text = request.reason,
                    color = colors.textDim,
                    style = type.caption,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            val url = request.url
            if (url != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier
                        .height(34.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.surfaceRaised)
                        .pcHoverHighlight()
                        .clickable { runCatching { uriHandler.openUri(url) } }
                        .padding(horizontal = 12.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.OpenInNew,
                        contentDescription = null,
                        tint = colors.textDim,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(text = "Open page", color = colors.text, style = type.chip)
                }
            }

            for ((idx, field) in fields.withIndex()) {
                val value = fieldValues[field.name].orEmpty()
                val revealed = revealedMap[field.name] == true
                val maskInput = field.isSecret && !revealed
                val isLast = idx == fields.lastIndex

                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    if (!singleMode) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(text = field.label, color = colors.textDim, style = type.label)
                            if (field.optional) {
                                Text(text = "Optional", color = colors.textFaint, style = type.micro)
                            }
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.bg)
                            .border(0.5.dp, colors.hairline, RoundedCornerShape(12.dp))
                            .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                    ) {
                        Box(
                            contentAlignment = Alignment.CenterStart,
                            modifier = Modifier
                                .weight(1f)
                                .padding(vertical = 6.dp),
                        ) {
                            if (value.isEmpty()) {
                                Text(
                                    text = field.placeholder?.takeIf { it.isNotBlank() }
                                        ?: if (field.isSecret) "Enter ${field.label.lowercase()}…" else "Enter value…",
                                    color = colors.textFaint,
                                    style = type.body,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            BasicTextField(
                                value = value,
                                onValueChange = { fieldValues[field.name] = it },
                                enabled = !submitting,
                                singleLine = true,
                                textStyle = type.body.copy(color = colors.text),
                                cursorBrush = SolidColor(colors.accent),
                                visualTransformation = if (maskInput) {
                                    PasswordVisualTransformation()
                                } else {
                                    VisualTransformation.None
                                },
                                keyboardOptions = KeyboardOptions(
                                    // Password keyboards skip the IME dictionary and learning.
                                    keyboardType = if (field.isSecret) KeyboardType.Password else KeyboardType.Email,
                                    autoCorrectEnabled = false,
                                    imeAction = if (isLast) ImeAction.Done else ImeAction.Next,
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }

                        if (field.isSecret) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .pcHoverHighlight()
                                    .clickable { revealedMap[field.name] = !revealed },
                            ) {
                                Icon(
                                    imageVector = if (revealed) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = if (revealed) "Hide value" else "Show value",
                                    tint = colors.textDim,
                                    modifier = Modifier.size(17.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        HorizontalDivider(thickness = 0.5.dp, color = colors.hairline)

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Spacer(Modifier.weight(1f))
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .height(38.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.surfaceRaised)
                    .pcHoverHighlight(enabled = !submitting)
                    .clickable(enabled = !submitting) {
                        fieldValues.clear()
                        revealedMap.clear()
                        onSubmitSecret(request, null)
                    }
                    .padding(horizontal = 14.dp),
            ) {
                Text(text = "Decline", color = colors.textDim, style = type.chip)
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .height(38.dp)
                    .alpha(if (canSave || submitting) 1f else 0.45f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (canSave || submitting) colors.accent else colors.surfaceRaised)
                    .pcHoverHighlight(enabled = canSave)
                    .clickable(enabled = canSave) {
                        val snapshot = fields.associate { it.name to fieldValues[it.name].orEmpty() }
                        fieldValues.clear()
                        revealedMap.clear()
                        onSubmitSecret(request, snapshot)
                    }
                    .padding(horizontal = 16.dp),
            ) {
                if (submitting) {
                    CircularProgressIndicator(
                        color = colors.onAccent,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(15.dp),
                    )
                }
                Text(
                    text = "Save",
                    color = if (canSave || submitting) colors.onAccent else colors.textFaint,
                    style = type.chip.copy(fontWeight = FontWeight.SemiBold),
                )
            }
        }
    }
}
