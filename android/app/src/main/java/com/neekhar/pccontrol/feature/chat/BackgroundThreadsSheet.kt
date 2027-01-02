package com.neekhar.pccontrol.feature.chat

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.neekhar.pccontrol.core.platform.MarkdownStripper
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.LocalPcWindowInfo
import com.neekhar.pccontrol.core.ui.PcBottomSheet
import com.neekhar.pccontrol.core.ui.PcButton
import com.neekhar.pccontrol.core.ui.PcButtonVariant
import com.neekhar.pccontrol.core.ui.PcConfirmDialog
import com.neekhar.pccontrol.core.ui.PcEmptyState
import com.neekhar.pccontrol.core.ui.PcListCard
import com.neekhar.pccontrol.core.ui.PcListRow
import com.neekhar.pccontrol.core.ui.PcSectionLabel
import com.neekhar.pccontrol.core.ui.PcStatusDot
import com.neekhar.pccontrol.core.ui.pcHoverHighlight
import kotlinx.coroutines.delay

@Composable
internal fun rememberThreadsPill(threads: List<ChatBackgroundThread>, seen: Double): BackgroundThreadsPillState? {
    // Wake once at expiry instead of ticking the entire chat header.
    var now by remember(threads, seen) { mutableStateOf(System.currentTimeMillis() / 1000.0) }
    val pill = ChatLogic.backgroundThreadsPill(threads, seen, now)
    if (pill?.count == 0) {
        val expires = threads.maxOf { it.settledAt ?: 0.0 } + ChatLogic.RECENT_PILL_SECONDS
        LaunchedEffect(expires) {
            delay(((expires - now) * 1000).toLong() + 1)
            now = expires
        }
    }
    return pill
}

@Composable
internal fun BackgroundThreadsPill(pill: BackgroundThreadsPillState, onClick: () -> Unit) {
    val colors = LocalPcColors.current
    val shape = RoundedCornerShape(999.dp)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .sizeIn(minWidth = 44.dp, minHeight = 44.dp)
            .clip(shape)
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier
                .clip(shape)
                .background(colors.surfaceRaised.copy(alpha = 0.92f))
                .border(0.5.dp, colors.hairline, shape)
                .pcHoverHighlight()
                .padding(horizontal = 9.dp, vertical = 6.dp),
        ) {
            Icon(
                Icons.Rounded.AccountTree,
                contentDescription = when {
                    pill.needsInput -> "Background threads need your input"
                    pill.count == 0 -> "Recent background threads"
                    else -> "Background threads"
                },
                tint = if (pill.count == 0) colors.textFaint else colors.textDim,
                modifier = Modifier.size(14.dp),
            )
            if (pill.count > 0) {
                Text(
                    text = pill.count.toString(),
                    color = if (pill.needsInput) colors.warn else colors.textDim,
                    style = LocalPcType.current.caption.tabular().copy(fontWeight = FontWeight.Medium),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BackgroundThreadsSheet(
    state: ChatUiState,
    viewModel: ChatViewModel,
    onDismiss: () -> Unit,
    onInput: () -> Unit,
    onFullPeek: (T3ThreadPeekTarget) -> Unit,
    onOpen: (String) -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val maxHeight = (LocalPcWindowInfo.current.heightDp * 0.72f).dp
    var expanded by remember { mutableStateOf<String?>(null) }
    var confirmStop by remember { mutableStateOf<String?>(null) }
    val sections = remember(state.threads) {
        listOf(
            "Needs you" to state.threads.filter { it.state == "needs_input" },
            "Running" to state.threads.filter { it.state == "running" },
            "Recent" to state.threads.filterNot { it.active },
        ).filter { it.second.isNotEmpty() }
    }
    LaunchedEffect(Unit) { viewModel.refreshBackgroundThreads() }
    LaunchedEffect(state.threads) {
        viewModel.markRecentThreadsSeen()
        if (state.threads.none { it.threadId == expanded }) expanded = null
        if (state.threads.none { it.threadId == confirmStop && it.canStop }) confirmStop = null
    }
    val selected = state.threads.firstOrNull { it.threadId == expanded }
    LaunchedEffect(selected?.threadId, selected?.updatedAt) {
        selected?.let { viewModel.requestT3ThreadPeek(it.threadId, force = true) }
    }

    PcBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = colors.bg,
    ) {
        Text("Background threads", style = type.collapsedTitle, fontWeight = FontWeight.SemiBold, color = colors.text)
        ThreadConnection(state.sseConnected, state.threadsUpdatedAt, state.threads.count { it.active }, viewModel::reconnectNow)
        LazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = maxHeight),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (sections.isEmpty()) {
                item { PcEmptyState(icon = Icons.Rounded.AccountTree, title = "No background threads") }
            }
            sections.forEach { (label, rows) ->
                item(key = label) {
                    Column {
                        PcSectionLabel(
                            label = label,
                            modifier = Modifier.heightIn(min = 44.dp),
                            trailing = if (label == "Recent") {
                                {
                                    Box(
                                        modifier = Modifier
                                            .clickable(role = Role.Button, onClick = viewModel::clearRecentThreads)
                                            .sizeIn(minWidth = 44.dp, minHeight = 44.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text("Clear", style = type.caption, color = colors.textDim)
                                    }
                                }
                            } else null,
                        )
                        PcListCard {
                            rows.forEachIndexed { index, row ->
                                key(row.threadId) {
                                    Column(Modifier.animateContentSize()) {
                                        ThreadRow(row) {
                                            if (row.state == "needs_input" && viewModel.focusThreadInput(row)) {
                                                onInput()
                                            } else {
                                                expanded = if (expanded == row.threadId) null else row.threadId
                                            }
                                        }
                                        if (expanded == row.threadId) {
                                            ThreadDetails(
                                                row = row,
                                                peek = state.t3ThreadPeeks[row.threadId],
                                                loading = row.threadId in state.t3ThreadPeekLoading,
                                                onStop = { confirmStop = row.threadId },
                                                onUnwatch = { viewModel.unwatchBackgroundThread(row.threadId) },
                                                onFullPeek = { onFullPeek(T3ThreadPeekTarget(row.title, row.link.orEmpty(), row.threadId)) },
                                                onOpen = onOpen,
                                            )
                                        }
                                    }
                                    if (index < rows.lastIndex) {
                                        HorizontalDivider(Modifier.padding(start = 37.dp), 0.5.dp, colors.hairline)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    state.threads.firstOrNull { it.threadId == confirmStop && it.canStop }?.let { row ->
        PcConfirmDialog(
            title = "Stop thread?",
            message = "Stop “${row.title}”? Work in progress may be lost.",
            confirmLabel = "Stop",
            confirmVariant = PcButtonVariant.Danger,
            onConfirm = {
                confirmStop = null
                viewModel.stopBackgroundThread(row.threadId)
            },
            onDismiss = { confirmStop = null },
        )
    }
}

@Composable
private fun ThreadConnection(connected: Boolean, updated: Long, active: Int, reconnect: () -> Unit) {
    val colors = LocalPcColors.current
    val label = when {
        connected -> "Live · $active active"
        updated > 0 -> "Updated ${(threadClock() - updated).toLong().coerceAtLeast(0)}s ago"
        else -> "Offline · Reconnect"
    }
    Row(
        modifier = Modifier
            .clickable(enabled = !connected, role = Role.Button, onClickLabel = "Reconnect", onClick = reconnect)
            .heightIn(min = 44.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PcStatusDot(color = if (connected) colors.accent else colors.textFaint)
        Text(label, color = if (connected) colors.textDim else colors.textFaint, style = LocalPcType.current.caption.tabular())
    }
}

@Composable
private fun ThreadRow(row: ChatBackgroundThread, onClick: () -> Unit) {
    val colors = LocalPcColors.current
    val tone = when (row.state) {
        "needs_input" -> colors.warn
        "running" -> colors.accent
        "failed" -> colors.bad
        else -> colors.textFaint
    }
    val metadata = listOfNotNull(
        row.project?.takeUnless { it.startsWith("mcp:") },
        row.provider,
        row.model?.let { ChatLogic.shortModelLabel(it) },
    ).joinToString(" · ")
    val detail = listOfNotNull(
        row.state.takeUnless { row.active }?.replaceFirstChar { it.uppercase() },
        row.latestStep,
    ).joinToString(" · ")
    PcListRow(
        title = row.title,
        leading = { PcStatusDot(color = tone) },
        subtitleContent = {
            Column {
                listOf(metadata, detail).filter { it.isNotBlank() }.forEach {
                    Text(it, color = colors.textFaint, style = LocalPcType.current.caption.tabular(),
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        },
        trailingContent = { ThreadElapsed(row.startedAt, row.settledAt) },
        showDivider = false,
        onClick = onClick,
    )
}

@Composable
private fun threadClock(): Double {
    val now by produceState(initialValue = System.currentTimeMillis() / 1000.0) {
        while (true) {
            delay(1_000)
            value = System.currentTimeMillis() / 1000.0
        }
    }
    return now
}

@Composable
private fun ThreadElapsed(start: Double?, end: Double?) {
    if (start == null) return
    val seconds = (end ?: threadClock()) - start
    Text(ChatLogic.formatProgressDuration(seconds), style = LocalPcType.current.caption.tabular(),
        color = LocalPcColors.current.textDim)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ThreadDetails(
    row: ChatBackgroundThread,
    peek: T3ThreadPeekResponse?,
    loading: Boolean,
    onStop: () -> Unit,
    onUnwatch: () -> Unit,
    onFullPeek: () -> Unit,
    onOpen: (String) -> Unit,
) {
    val preview = remember(peek?.lastAssistantMessage) {
        MarkdownStripper.stripForNotification(peek?.lastAssistantMessage.orEmpty())
    }
    Column(
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = preview.ifBlank { if (loading) "Loading…" else "No assistant message yet" },
            color = LocalPcColors.current.textDim,
            style = LocalPcType.current.body.tabular(),
            maxLines = 6,
            overflow = TextOverflow.Ellipsis,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (row.canStop) PcButton("Stop", onStop, variant = PcButtonVariant.Danger)
            if (row.canUnwatch) PcButton("Stop watching", onUnwatch, variant = PcButtonVariant.Subtle)
            PcButton("Full peek", onFullPeek, variant = PcButtonVariant.Subtle)
            PcButton("Open in T3", { row.link?.let(onOpen) }, variant = PcButtonVariant.Subtle,
                enabled = !row.link.isNullOrBlank())
        }
    }
}
