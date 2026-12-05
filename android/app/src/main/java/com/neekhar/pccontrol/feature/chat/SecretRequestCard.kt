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
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.ui.pcHoverHighlight

/**
 * Private masked secret input card for pending T3 secret requests or detected credential prompts.
 * Values are masked by default with an explicit visibility toggle and submitted securely without
 * echoing the plaintext secret into the chat message list.
 */
@Composable
fun SecretRequestCard(
    request: PendingUserRequest,
    submitting: Boolean,
    onSubmitSecret: (request: PendingUserRequest, fieldValues: Map<String, String>) -> Unit,
    onDismiss: (requestId: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current

    val fields = remember(request.requestId, request.secretFields) {
        if (request.secretFields.isNotEmpty()) {
            request.secretFields
        } else {
            listOf(
                PendingSecretField(
                    name = "value",
                    label = request.title ?: "Secret",
                    placeholder = "Enter token or password",
                    isSecret = true,
                ),
            )
        }
    }

    val fieldValues = remember(request.requestId) { mutableStateMapOf<String, String>() }
    val revealedMap = remember(request.requestId) { mutableStateMapOf<String, Boolean>() }

    val allFilled = fields.all { !fieldValues[it.name].isNullOrBlank() }
    val canSubmit = !submitting && allFilled

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.surface)
            .border(0.75.dp, colors.accent.copy(alpha = 0.45f), RoundedCornerShape(16.dp)),
    ) {
        // Header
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
                    text = request.title?.takeIf { it.isNotBlank() } ?: "Private secret input",
                    color = colors.text,
                    style = type.cardTitle.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "Masked · Never echoed into chat",
                    color = colors.textFaint,
                    style = type.micro,
                    maxLines = 1,
                )
            }
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .pcHoverHighlight(enabled = !submitting)
                    .clickable(enabled = !submitting) { onDismiss(request.requestId) },
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Cancel secret input",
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
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            for (field in fields) {
                val value = fieldValues[field.name].orEmpty()
                val revealed = revealedMap[field.name] == true
                val maskInput = field.isSecret && !revealed

                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    if (fields.size > 1 || field.label.isNotBlank()) {
                        Text(
                            text = field.label,
                            color = colors.textDim,
                            style = type.label,
                        )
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
                                        ?: if (field.isSecret) "Enter secret value…" else "Enter value…",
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
                                    keyboardType = if (field.isSecret) KeyboardType.Password else KeyboardType.Text,
                                    autoCorrectEnabled = false,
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
                                    contentDescription = if (revealed) "Hide secret" else "Show secret",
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
                    .clickable(enabled = !submitting) { onDismiss(request.requestId) }
                    .padding(horizontal = 14.dp),
            ) {
                Text(
                    text = "Cancel",
                    color = colors.textDim,
                    style = type.chip,
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .height(38.dp)
                    .alpha(if (canSubmit) 1f else 0.45f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (canSubmit) colors.accent else colors.surfaceRaised)
                    .pcHoverHighlight(enabled = canSubmit)
                    .clickable(enabled = canSubmit) {
                        val snapshot = fields.associate { it.name to fieldValues[it.name].orEmpty() }
                        // Clear local field buffers immediately on submission
                        fieldValues.clear()
                        revealedMap.clear()
                        onSubmitSecret(request, snapshot)
                    }
                    .padding(horizontal = 14.dp),
            ) {
                if (submitting) {
                    CircularProgressIndicator(
                        color = colors.onAccent,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(15.dp),
                    )
                } else {
                    Icon(
                        imageVector = Icons.Rounded.Lock,
                        contentDescription = null,
                        tint = if (canSubmit) colors.onAccent else colors.textFaint,
                        modifier = Modifier.size(14.dp),
                    )
                }
                Text(
                    text = "Submit securely",
                    color = if (canSubmit) colors.onAccent else colors.textFaint,
                    style = type.chip.copy(fontWeight = FontWeight.SemiBold),
                )
            }
        }
    }
}

/**
 * Builds a synthetic [PendingUserRequest] of kind [PendingRequestKind.SECRET] when the latest
 * completed assistant message explicitly prompts the user for a password, token, API key, or PIN.
 */
object SecretPromptDetector {
    const val SYNTHETIC_PREFIX = "detected-secret:"

    fun detectFromLatestAssistant(
        messages: List<ChatMessage>,
        running: Boolean,
        dismissedIds: Set<String>,
        hasActiveServerSecretRequest: Boolean,
    ): PendingUserRequest? {
        if (running || hasActiveServerSecretRequest) return null
        val last = messages.lastOrNull { !it.isSystem } ?: return null
        if (!last.isAssistant || last.isPending || last.isStreaming || last.isError) return null
        val syntheticId = "$SYNTHETIC_PREFIX${last.id}"
        if (syntheticId in dismissedIds) return null
        val text = last.text.trim()
        if (!PendingRequestParser.isLikelySecretPromptText(text)) return null

        val lower = text.lowercase()
        val inferredLabel = when {
            "sudo password" in lower -> "Sudo password"
            "api key" in lower || "api_key" in lower -> "API key"
            "access token" in lower || "bearer token" in lower || "auth token" in lower -> "Access token"
            "pairing code" in lower -> "Pairing code"
            "passphrase" in lower -> "Passphrase"
            "password" in lower -> "Password"
            "pin" in lower -> "PIN"
            else -> "Secret value"
        }

        val excerpt = text.lines()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && PendingRequestParser.isLikelySecretPromptText(it) }
            ?: text.take(180)

        return PendingUserRequest(
            requestId = syntheticId,
            threadId = null,
            kind = PendingRequestKind.SECRET,
            title = inferredLabel,
            reason = excerpt.take(220),
            secretFields = listOf(
                PendingSecretField(
                    name = "value",
                    label = inferredLabel,
                    placeholder = "Enter ${inferredLabel.lowercase()}…",
                    isSecret = true,
                ),
            ),
        )
    }
}
