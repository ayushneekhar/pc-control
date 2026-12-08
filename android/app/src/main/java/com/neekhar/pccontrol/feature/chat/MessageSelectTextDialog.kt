package com.neekhar.pccontrol.feature.chat

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.FormatQuote
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.MonoTextStyle
import com.neekhar.pccontrol.core.theme.PcMonoFontFamily
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.pcHorizontalWheelScroll
import com.neekhar.pccontrol.core.ui.pcHoverHighlight

/**
 * Full-message partial text selection dialog.
 *
 * Keeps native long-press action sheets, swipe-to-reply, scroll gestures, and clickable links in
 * the main chat timeline completely interference-free while letting users drag-select any exact
 * substring, path, ID, URL, or code snippet from a message.
 */
@Composable
fun MessageSelectTextDialog(
    msg: ChatMessage,
    onCopyAll: (String) -> Unit,
    onDismiss: () -> Unit,
    onQuoteInReply: ((ChatMessage, String) -> Unit)? = null,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val context = LocalContext.current
    val platformToolbar = LocalTextToolbar.current

    val rawText = remember(msg) { (msg.text.ifBlank { msg.error.orEmpty() }).trim() }
    val hasRichFormatting = remember(rawText) {
        rawText.contains("```") ||
            rawText.contains("**") ||
            rawText.contains("`") ||
            rawText.contains("](") ||
            rawText.contains("\n#") ||
            rawText.startsWith("#") ||
            rawText.contains("\n|") ||
            rawText.contains("<details", ignoreCase = true)
    }
    var showRaw by remember(msg.id) { mutableStateOf(false) }
    var activeCopyAction by remember(msg.id) { mutableStateOf<(() -> Unit)?>(null) }

    val capturingToolbar = remember(platformToolbar) {
        object : TextToolbar {
            override val status: TextToolbarStatus
                get() = platformToolbar.status

            override fun showMenu(
                rect: Rect,
                onCopyRequested: (() -> Unit)?,
                onPasteRequested: (() -> Unit)?,
                onCutRequested: (() -> Unit)?,
                onSelectAllRequested: (() -> Unit)?,
            ) {
                activeCopyAction = onCopyRequested
                platformToolbar.showMenu(
                    rect = rect,
                    onCopyRequested = onCopyRequested,
                    onPasteRequested = onPasteRequested,
                    onCutRequested = onCutRequested,
                    onSelectAllRequested = onSelectAllRequested,
                )
            }

            override fun hide() {
                activeCopyAction = null
                platformToolbar.hide()
            }
        }
    }

    val metaLabel = remember(msg) {
        when {
            msg.isUser -> "You"
            msg.isError -> "${ChatLogic.formatEngineLabel(msg.engine)} · Error"
            else -> ChatLogic.formatEngineLabel(msg.engine)
        }
    }
    val timeStr = remember(msg.createdAt) { ChatLogic.formatChatTime(msg.createdAt) }
    val selectionColors = remember(colors.accent) {
        TextSelectionColors(
            handleColor = colors.accent,
            backgroundColor = colors.accent.copy(alpha = 0.28f),
        )
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 24.dp),
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 680.dp)
                    .fillMaxWidth()
                    .heightIn(max = 640.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(colors.surface)
                    .border(0.5.dp, colors.hairline, RoundedCornerShape(18.dp)),
            ) {
                // Header
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 10.dp),
                ) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(1.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            text = "Select text",
                            color = colors.text,
                            style = type.cardTitle.copy(fontWeight = FontWeight.SemiBold),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = if (timeStr.isNotEmpty()) "$metaLabel · $timeStr" else metaLabel,
                            color = colors.textFaint,
                            style = type.caption.tabular(),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    if (hasRichFormatting) {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(colors.bg)
                                .border(0.5.dp, colors.hairline, RoundedCornerShape(999.dp))
                                .padding(2.dp),
                        ) {
                            SelectModeChip(
                                label = "Formatted",
                                selected = !showRaw,
                                onClick = { showRaw = false },
                            )
                            SelectModeChip(
                                label = "Raw",
                                selected = showRaw,
                                onClick = { showRaw = true },
                            )
                        }
                    }

                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(colors.surfaceRaised)
                            .pcHoverHighlight()
                            .clickable(onClick = onDismiss),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Close",
                            tint = colors.textDim,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }

                HorizontalDivider(color = colors.hairline, thickness = 0.5.dp)

                // Selectable body
                val scrollState = rememberScrollState()
                CompositionLocalProvider(
                    LocalTextSelectionColors provides selectionColors,
                    LocalTextToolbar provides capturingToolbar,
                ) {
                    SelectionContainer(
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .fillMaxWidth()
                            .verticalScroll(scrollState)
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                    ) {
                        if (showRaw || msg.isError) {
                            Text(
                                text = rawText,
                                color = if (msg.isError) colors.bad else colors.text,
                                style = if (showRaw) {
                                    MonoTextStyle.copy(fontSize = 13.sp, lineHeight = 20.sp)
                                } else {
                                    type.body.copy(fontSize = 15.sp, lineHeight = 23.sp)
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            SelectableMarkdownContent(text = rawText)
                        }
                    }
                }

                HorizontalDivider(color = colors.hairline, thickness = 0.5.dp)

                // Footer bar
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                ) {
                    Text(
                        text = if (activeCopyAction != null) "Selection ready" else "Drag to select",
                        color = if (activeCopyAction != null) colors.accent else colors.textFaint,
                        style = type.caption,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (onQuoteInReply != null && rawText.isNotBlank()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(if (activeCopyAction != null) colors.accentSoft else colors.surfaceRaised)
                                .border(
                                    0.5.dp,
                                    if (activeCopyAction != null) colors.accent.copy(alpha = 0.6f) else colors.hairline,
                                    RoundedCornerShape(999.dp),
                                )
                                .pcHoverHighlight()
                                .clickable {
                                    var excerpt = rawText
                                    val copyCb = activeCopyAction
                                    if (copyCb != null) {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                        runCatching { copyCb.invoke() }
                                        val selected = runCatching {
                                            cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim()
                                        }.getOrNull()
                                        if (!selected.isNullOrBlank()) {
                                            excerpt = selected
                                        }
                                    }
                                    onQuoteInReply(msg, excerpt)
                                    onDismiss()
                                }
                                .padding(horizontal = 11.dp, vertical = 6.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.FormatQuote,
                                contentDescription = null,
                                tint = colors.accent,
                                modifier = Modifier.size(14.dp),
                            )
                            Text(
                                text = "Quote in reply",
                                color = if (activeCopyAction != null) colors.accent else colors.text,
                                style = type.caption.copy(fontWeight = FontWeight.Medium),
                            )
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(colors.surfaceRaised)
                            .border(0.5.dp, colors.hairline, RoundedCornerShape(999.dp))
                            .pcHoverHighlight()
                            .clickable {
                                onCopyAll(rawText)
                                onDismiss()
                            }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ContentCopy,
                            contentDescription = null,
                            tint = colors.accent,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = "Copy all",
                            color = colors.text,
                            style = type.caption.copy(fontWeight = FontWeight.Medium),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SelectModeChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(if (selected) colors.surfaceRaised else colors.bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 4.dp),
    ) {
        Text(
            text = label,
            color = if (selected) colors.text else colors.textFaint,
            style = type.micro.copy(fontWeight = FontWeight.Medium),
        )
    }
}

private val SelectableQuoteShape = RoundedCornerShape(
    topStart = 3.dp,
    bottomStart = 3.dp,
    topEnd = 8.dp,
    bottomEnd = 8.dp,
)

@Composable
private fun SelectableMarkdownContent(text: String) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val segments = remember(text) { ChatMarkdownCache.segments(text) }
    val bodyStyle = type.body.copy(fontSize = 15.sp, lineHeight = 23.5.sp)

    Column(
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        for (seg in segments) {
            when (seg) {
                is MessageSegment.CodeBlock -> {
                    val codeScroll = rememberScrollState()
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.bg)
                            .border(0.5.dp, colors.hairline, RoundedCornerShape(12.dp)),
                    ) {
                        if (seg.lang.isNotBlank()) {
                            Text(
                                text = seg.lang,
                                color = colors.textFaint,
                                fontFamily = PcMonoFontFamily,
                                fontSize = 11.sp,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            )
                            HorizontalDivider(color = colors.hairline, thickness = 0.5.dp)
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .pcHorizontalWheelScroll(codeScroll)
                                .horizontalScroll(codeScroll)
                                .padding(horizontal = 10.dp, vertical = 9.dp),
                        ) {
                            Text(
                                text = seg.code,
                                color = colors.text,
                                style = MonoTextStyle.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                            )
                        }
                    }
                }

                is MessageSegment.Table -> {
                    val tableText = remember(seg) {
                        buildString {
                            append(seg.headers.joinToString(" | "))
                            for (row in seg.rows) {
                                append('\n')
                                append(row.joinToString(" | "))
                            }
                        }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.bg)
                            .border(0.5.dp, colors.hairline, RoundedCornerShape(12.dp))
                            .padding(horizontal = 10.dp, vertical = 9.dp),
                    ) {
                        Text(
                            text = tableText,
                            color = colors.text,
                            style = MonoTextStyle.copy(fontSize = 12.5.sp, lineHeight = 19.sp),
                        )
                    }
                }

                is MessageSegment.Image -> {
                    val label = seg.alt.ifBlank { seg.url }
                    Text(
                        text = label,
                        color = colors.textDim,
                        style = type.caption,
                    )
                }

                is MessageSegment.Details -> {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(colors.bg)
                            .border(0.5.dp, colors.hairline, RoundedCornerShape(10.dp))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = seg.summary,
                            color = colors.text,
                            style = type.caption.copy(fontWeight = FontWeight.SemiBold),
                        )
                        if (seg.body.isNotBlank()) {
                            SelectableMarkdownContent(text = seg.body)
                        }
                    }
                }

                is MessageSegment.Text -> {
                    val blocks = remember(seg.text) { ChatMarkdownCache.blocks(seg.text) }
                    val blockAnnotatedStrings = remember(blocks, colors) {
                        blocks.map { block ->
                            when (block) {
                                is MdBlock.Heading -> buildInlineAnnotatedString(
                                    raw = block.text,
                                    textColor = if (block.level == 6) colors.textDim else colors.text,
                                    accentColor = colors.accent,
                                    codeBg = colors.surfaceRaised,
                                    clickableLinks = false,
                                    onOpenUrl = {},
                                )

                                is MdBlock.HorizontalRule -> null

                                is MdBlock.Blockquote -> buildInlineAnnotatedString(
                                    raw = block.lines.joinToString("\n"),
                                    textColor = colors.textDim,
                                    accentColor = colors.accent,
                                    codeBg = colors.surfaceRaised,
                                    clickableLinks = false,
                                    onOpenUrl = {},
                                )

                                is MdBlock.BulletItem -> buildInlineAnnotatedString(
                                    raw = block.text,
                                    textColor = colors.text,
                                    accentColor = colors.accent,
                                    codeBg = colors.surfaceRaised,
                                    clickableLinks = false,
                                    onOpenUrl = {},
                                )

                                is MdBlock.OrderedItem -> buildInlineAnnotatedString(
                                    raw = block.text,
                                    textColor = colors.text,
                                    accentColor = colors.accent,
                                    codeBg = colors.surfaceRaised,
                                    clickableLinks = false,
                                    onOpenUrl = {},
                                )

                                is MdBlock.Paragraph -> buildInlineAnnotatedString(
                                    raw = block.text,
                                    textColor = colors.text,
                                    accentColor = colors.accent,
                                    codeBg = colors.surfaceRaised,
                                    clickableLinks = false,
                                    onOpenUrl = {},
                                )
                            }
                        }
                    }
                    Column(
                        verticalArrangement = Arrangement.spacedBy(7.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        blocks.forEachIndexed { idx, block ->
                            val annotated = blockAnnotatedStrings[idx]
                            when (block) {
                                is MdBlock.Heading -> {
                                    val fontSize = when (block.level) {
                                        1 -> 18.sp
                                        2 -> 17.sp
                                        3 -> 16.sp
                                        4 -> 15.sp
                                        else -> 14.5.sp
                                    }
                                    Text(
                                        text = annotated ?: AnnotatedString(block.text),
                                        style = type.cardTitle.copy(
                                            fontSize = fontSize,
                                            lineHeight = (fontSize.value + 6f).sp,
                                            fontWeight = if (block.level <= 4) FontWeight.SemiBold else FontWeight.Medium,
                                        ),
                                    )
                                }

                                is MdBlock.HorizontalRule -> {
                                    HorizontalDivider(
                                        color = colors.hairline,
                                        thickness = 0.5.dp,
                                        modifier = Modifier.padding(vertical = 4.dp),
                                    )
                                }

                                is MdBlock.Blockquote -> {
                                    val startPad = ((block.indent * 14) + ((block.depth - 1).coerceAtLeast(0) * 10)).dp
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(start = startPad)
                                            .height(IntrinsicSize.Min)
                                            .clip(SelectableQuoteShape)
                                            .background(colors.bg),
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .width(3.dp)
                                                .fillMaxHeight()
                                                .background(colors.accent.copy(alpha = 0.65f)),
                                        )
                                        if (block.depth > 1) {
                                            repeat((block.depth - 1).coerceAtMost(2)) {
                                                Box(
                                                    modifier = Modifier
                                                        .padding(start = 3.dp)
                                                        .width(2.dp)
                                                        .fillMaxHeight()
                                                        .background(colors.accent.copy(alpha = 0.35f)),
                                                )
                                            }
                                        }
                                        Text(
                                            text = annotated ?: AnnotatedString(block.lines.joinToString("\n")),
                                            style = type.body.copy(fontSize = 14.5.sp, lineHeight = 21.5.sp),
                                            modifier = Modifier
                                                .weight(1f)
                                                .padding(horizontal = 12.dp, vertical = 8.dp),
                                        )
                                    }
                                }

                                is MdBlock.BulletItem -> {
                                    Row(
                                        verticalAlignment = Alignment.Top,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(start = (block.indent * 14).dp),
                                    ) {
                                        Text(
                                            text = "•",
                                            color = colors.textDim,
                                            style = bodyStyle,
                                        )
                                        Text(
                                            text = annotated ?: AnnotatedString(block.text),
                                            style = bodyStyle,
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                }

                                is MdBlock.OrderedItem -> {
                                    Row(
                                        verticalAlignment = Alignment.Top,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(start = (block.indent * 14).dp),
                                    ) {
                                        Text(
                                            text = block.marker,
                                            color = colors.textDim,
                                            style = type.body.tabular().copy(
                                                fontSize = 14.sp,
                                                lineHeight = 23.5.sp,
                                                fontWeight = FontWeight.Medium,
                                            ),
                                            modifier = Modifier.widthIn(min = 20.dp),
                                        )
                                        Text(
                                            text = annotated ?: AnnotatedString(block.text),
                                            style = bodyStyle,
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                }

                                is MdBlock.Paragraph -> {
                                    Text(
                                        text = annotated ?: AnnotatedString(block.text),
                                        style = bodyStyle,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
