package com.neekhar.pccontrol.feature.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.pcHoverHighlight
import kotlinx.coroutines.delay

/**
 * Inline Chat card rendered alongside pending input cards ([SecretRequestCard]) when `helium-pilot`
 * hits a CAPTCHA / 2FA / login wall and opens a remote browser handoff session.
 *
 * Strictly follows `docs/DESIGN.md` ("A · Native"): `#141414` surface, 16dp radius, subtle
 * hairline border, tabular-num countdown, mint `#3DDC97` used sparingly for the primary CTA.
 */
@Composable
fun BrowserHandoffCard(
    session: BrowserHandoffSession,
    busy: Boolean,
    previewBitmap: ImageBitmap? = null,
    activeCount: Int = 1,
    onTakeControl: (BrowserHandoffSession) -> Unit,
    onCancel: (BrowserHandoffSession) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current

    var nowMs by remember(session.id) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(session.id, session.expiresAt) {
        if (session.expiresAt <= 0L) return@LaunchedEffect
        while (true) {
            nowMs = System.currentTimeMillis()
            if (nowMs >= session.expiresAt) break
            delay(1_000L)
        }
    }

    val remainingSec = BrowserHandoffGeometry.remainingSeconds(session.expiresAt, nowMs)
    val countdownText = remainingSec?.let { BrowserHandoffGeometry.formatCountdown(it) }
    val countdownColor = when {
        remainingSec == null -> colors.textFaint
        remainingSec <= 15 -> colors.bad
        remainingSec <= 60 -> colors.warn
        else -> colors.textDim
    }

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
                .padding(start = 14.dp, end = 12.dp, top = 11.dp, bottom = 9.dp),
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(colors.accentSoft),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Public,
                    contentDescription = null,
                    tint = colors.accent,
                    modifier = Modifier.size(15.dp),
                )
            }
            Column(
                verticalArrangement = Arrangement.spacedBy(1.dp),
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = "Browser action needed",
                    color = colors.text,
                    style = type.cardTitle.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = session.displayDomain,
                        color = colors.textDim,
                        style = type.micro,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (countdownText != null) {
                        Text(
                            text = "·",
                            color = colors.textFaint,
                            style = type.micro,
                        )
                        Text(
                            text = countdownText,
                            color = countdownColor,
                            style = type.micro.tabular(),
                            maxLines = 1,
                        )
                    }
                }
            }
            if (activeCount > 1) {
                Text(
                    text = "+${activeCount - 1} more",
                    color = colors.textDim,
                    style = type.micro.tabular(),
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(colors.surfaceRaised)
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
        }

        HorizontalDivider(thickness = 0.5.dp, color = colors.hairline)

        Column(
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 11.dp),
        ) {
            if (session.reason.isNotBlank()) {
                Text(
                    text = session.reason,
                    color = colors.textDim,
                    style = type.caption,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (previewBitmap != null) {
                val aspect = (session.safeViewportWidth.toFloat() / session.safeViewportHeight.toFloat())
                    .coerceIn(1.1f, 2.2f)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 132.dp)
                        .aspectRatio(aspect, matchHeightConstraintsFirst = true)
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.bg)
                        .border(0.5.dp, colors.hairline, RoundedCornerShape(12.dp))
                        .clickable(enabled = !busy) { onTakeControl(session) },
                ) {
                    Image(
                        bitmap = previewBitmap,
                        contentDescription = "Live browser preview",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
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
                    .alpha(if (busy) 0.5f else 1f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.surfaceRaised)
                    .pcHoverHighlight(enabled = !busy)
                    .clickable(enabled = !busy) { onCancel(session) }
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
                    .alpha(if (busy) 0.6f else 1f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.accent)
                    .pcHoverHighlight(enabled = !busy)
                    .clickable(enabled = !busy) { onTakeControl(session) }
                    .padding(horizontal = 14.dp),
            ) {
                if (busy) {
                    CircularProgressIndicator(
                        color = colors.onAccent,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(14.dp),
                    )
                } else {
                    Icon(
                        imageVector = Icons.Rounded.TouchApp,
                        contentDescription = null,
                        tint = colors.onAccent,
                        modifier = Modifier.size(16.dp),
                    )
                }
                Text(
                    text = "Take Control",
                    color = colors.onAccent,
                    style = type.chip.copy(fontWeight = FontWeight.SemiBold),
                )
            }
        }
    }
}
