package com.neekhar.pccontrol.feature.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.neekhar.pccontrol.R
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.BreathingDot
import com.neekhar.pccontrol.core.ui.PcBottomSheet
import com.neekhar.pccontrol.core.ui.pcHoverHighlight
import java.util.Locale

@Immutable
data class T3ThreadPeekTarget(
    val label: String,
    val url: String,
    val threadId: String,
)

/**
 * Live status chip for a T3 Code thread link embedded in a chat message.
 * Fetches live thread state (`working`, `completed`, `failed`, `idle`) and model badge from
 * `/pc/api/chat/t3-thread`, opens [LiveThreadPeekSheet] on tap, and lets the user launch T3 Code
 * directly via the trailing open button.
 */
@Composable
fun LiveT3ThreadLinkChip(
    label: String,
    url: String,
    peek: T3ThreadPeekResponse?,
    onRequestPeek: (String) -> Unit,
    onPeekClick: (T3ThreadPeekTarget) -> Unit,
    onOpenUrl: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val threadId = remember(url) { ChatLogic.extractT3ThreadId(url) }

    LaunchedEffect(threadId) {
        if (!threadId.isNullOrBlank()) {
            onRequestPeek(threadId)
        }
    }

    val status = peek?.status?.lowercase(Locale.US)
    val modelShort = remember(peek?.model) {
        peek?.model?.takeIf { it.isNotBlank() }?.let { ChatLogic.shortModelLabel(it) }.orEmpty()
    }
    val displayLabel = remember(label, peek?.title) {
        val peekTitle = peek?.title?.trim().orEmpty()
        if (label == "Open T3 thread" && peekTitle.isNotEmpty()) peekTitle else label
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(colors.surface)
            .border(0.5.dp, colors.hairline, RoundedCornerShape(12.dp))
            .pcHoverHighlight()
            .clickable {
                if (!threadId.isNullOrBlank()) {
                    onPeekClick(T3ThreadPeekTarget(label = displayLabel, url = url, threadId = threadId))
                } else {
                    onOpenUrl(url)
                }
            }
            .padding(start = 11.dp, end = 6.dp, top = 7.dp, bottom = 7.dp),
    ) {
        Image(
            painter = painterResource(id = R.drawable.ic_brand_t3code),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(20.dp)
                .clip(RoundedCornerShape(5.dp)),
        )

        Text(
            text = displayLabel,
            color = colors.text,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )

        if (modelShort.isNotEmpty()) {
            Text(
                text = modelShort,
                color = colors.textDim,
                style = type.micro.copy(fontWeight = FontWeight.Medium),
                maxLines = 1,
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(colors.surfaceRaised)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }

        T3ThreadStatusBadge(status = status)

        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(26.dp)
                .clip(CircleShape)
                .pcHoverHighlight()
                .clickable { onOpenUrl(url) },
        ) {
            Icon(
                imageVector = Icons.Rounded.OpenInNew,
                contentDescription = "Open in T3 Code",
                tint = colors.textFaint,
                modifier = Modifier.size(14.dp),
            )
        }
    }
}

@Composable
private fun T3ThreadStatusBadge(status: String?) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    when (status) {
        "working", "running" -> {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(colors.accentSoft)
                    .padding(horizontal = 7.dp, vertical = 2.dp),
            ) {
                BreathingDot(
                    color = colors.accent,
                    size = 6.dp,
                    breathing = true,
                )
                Text(
                    text = "Working",
                    color = colors.accent,
                    style = type.micro.copy(fontWeight = FontWeight.SemiBold),
                )
            }
        }

        "completed" -> {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(colors.accentSoft)
                    .padding(horizontal = 7.dp, vertical = 2.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    tint = colors.accent,
                    modifier = Modifier.size(11.dp),
                )
                Text(
                    text = "Done",
                    color = colors.accent,
                    style = type.micro.copy(fontWeight = FontWeight.SemiBold),
                )
            }
        }

        "failed", "error" -> {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(colors.badSoft)
                    .padding(horizontal = 7.dp, vertical = 2.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.ErrorOutline,
                    contentDescription = null,
                    tint = colors.bad,
                    modifier = Modifier.size(11.dp),
                )
                Text(
                    text = "Failed",
                    color = colors.bad,
                    style = type.micro.copy(fontWeight = FontWeight.SemiBold),
                )
            }
        }

        else -> {
            Text(
                text = "T3",
                color = colors.accent,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(colors.accentSoft)
                    .padding(horizontal = 7.dp, vertical = 2.dp),
            )
        }
    }
}

/**
 * Native peek bottom sheet for a T3 Code thread showing live status, model, elapsed duration,
 * recent messages/output, and a primary "Open in T3 Code" button.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LiveThreadPeekSheet(
    target: T3ThreadPeekTarget,
    peek: T3ThreadPeekResponse?,
    loading: Boolean,
    onRefresh: () -> Unit,
    onOpenInT3: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val scrollState = rememberScrollState()

    val title = peek?.title?.takeIf { it.isNotBlank() } ?: target.label
    val providerShort = peek?.provider?.takeIf { it.isNotBlank() }?.let { formatT3ProviderLabel(it) }
    val modelShort = peek?.model?.takeIf { it.isNotBlank() }?.let { ChatLogic.shortModelLabel(it) }
    val elapsedText = peek?.elapsedMs?.takeIf { it > 0L }?.let { formatElapsedMillisCompact(it) }

    PcBottomSheet(
        onDismissRequest = onDismiss,
        contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 6.dp, bottom = 18.dp),
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            // Header
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Image(
                    painter = painterResource(id = R.drawable.ic_brand_t3code),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(28.dp)
                        .clip(RoundedCornerShape(7.dp)),
                )
                Column(
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = title,
                        color = colors.text,
                        style = type.cardTitle.copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        T3ThreadStatusBadge(status = peek?.status?.lowercase(Locale.US))
                        if (!providerShort.isNullOrBlank()) {
                            Text(
                                text = providerShort,
                                color = colors.textDim,
                                style = type.micro.copy(fontWeight = FontWeight.Medium),
                            )
                        }
                        if (!modelShort.isNullOrBlank()) {
                            Text(
                                text = if (!providerShort.isNullOrBlank()) "· $modelShort" else modelShort,
                                color = colors.textDim,
                                style = type.micro.copy(fontWeight = FontWeight.Medium),
                            )
                        }
                        if (!elapsedText.isNullOrBlank()) {
                            Text(
                                text = "· $elapsedText",
                                color = colors.textFaint,
                                style = type.micro.tabular(),
                            )
                        }
                    }
                }

                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(colors.surfaceRaised)
                        .pcHoverHighlight(enabled = !loading)
                        .clickable(enabled = !loading, onClick = onRefresh),
                ) {
                    if (loading) {
                        CircularProgressIndicator(
                            color = colors.accent,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(15.dp),
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "Refresh thread status",
                            tint = colors.textDim,
                            modifier = Modifier.size(17.dp),
                        )
                    }
                }
            }

            HorizontalDivider(color = colors.hairline, thickness = 0.5.dp)

            // Recent messages / output
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 84.dp, max = 340.dp)
                    .verticalScroll(scrollState),
            ) {
                when {
                    loading && peek == null -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(vertical = 16.dp),
                        ) {
                            CircularProgressIndicator(
                                color = colors.accent,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = "Loading thread status…",
                                color = colors.textDim,
                                style = type.body,
                            )
                        }
                    }

                    peek != null && peek.messages.isNotEmpty() -> {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            for (m in peek.messages.takeLast(6)) {
                                val isUser = m.role == ChatRoles.USER
                                Column(
                                    verticalArrangement = Arrangement.spacedBy(3.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(if (isUser) colors.surfaceRaised else colors.bg)
                                        .border(0.5.dp, colors.hairline, RoundedCornerShape(12.dp))
                                        .padding(horizontal = 12.dp, vertical = 9.dp),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(
                                            text = if (isUser) "Prompt" else "Assistant",
                                            color = if (isUser) colors.textDim else colors.accent,
                                            style = type.micro.copy(fontWeight = FontWeight.SemiBold),
                                        )
                                        val time = remember(m.createdAt) { ChatLogic.formatChatTime(m.createdAt) }
                                        if (time.isNotEmpty()) {
                                            Text(
                                                text = time,
                                                color = colors.textFaint,
                                                style = type.micro.tabular(),
                                            )
                                        }
                                    }
                                    Text(
                                        text = m.text,
                                        color = colors.text,
                                        style = type.body.copy(fontSize = 13.5.sp, lineHeight = 19.5.sp),
                                        maxLines = 12,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }

                    peek != null && peek.lastAssistantMessage.isNotBlank() -> {
                        Text(
                            text = peek.lastAssistantMessage,
                            color = colors.text,
                            style = type.body.copy(fontSize = 14.sp, lineHeight = 20.sp),
                        )
                    }

                    else -> {
                        Text(
                            text = "No recent messages available yet for this thread.",
                            color = colors.textFaint,
                            style = type.body,
                            modifier = Modifier.padding(vertical = 12.dp),
                        )
                    }
                }
            }

            // Primary action button (docs/DESIGN.md: accent bg + black text, height 44, radius 12)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.accent)
                    .clickable {
                        onOpenInT3()
                        onDismiss()
                    },
            ) {
                Icon(
                    imageVector = Icons.Rounded.OpenInNew,
                    contentDescription = null,
                    tint = colors.onAccent,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = "Open in T3 Code",
                    color = colors.onAccent,
                    style = type.body.copy(fontWeight = FontWeight.SemiBold),
                )
            }
        }
    }
}

private fun formatT3ProviderLabel(raw: String): String {
    val clean = raw.trim()
    val low = clean.lowercase(Locale.US)
    return when {
        low == "kiro" -> "Kiro"
        low.startsWith("kiro-") -> "Kiro ${clean.substring(5)}"
        low == "claudeagent" || low == "claude" -> "Claude"
        low == "antigravity" -> "Antigravity"
        low.startsWith("antigravity-") -> "Antigravity ${clean.substring(12)}"
        low == "opencode" -> "OpenCode"
        low == "codex" -> "Codex"
        low.startsWith("codex-") -> "Codex ${clean.substring(6)}"
        else -> clean.replaceFirstChar { it.uppercaseChar() }
    }
}
