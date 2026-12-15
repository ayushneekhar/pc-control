package com.neekhar.pccontrol.feature.agent

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.PcDimens
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.LocalPcWindowInfo
import com.neekhar.pccontrol.core.ui.PcDesktopTwoColumnRow
import com.neekhar.pccontrol.core.ui.PcEmptyState
import com.neekhar.pccontrol.core.ui.PcErrorBanner
import com.neekhar.pccontrol.core.ui.PcIconButton
import com.neekhar.pccontrol.core.ui.PcListCard
import com.neekhar.pccontrol.core.ui.PcListRow
import com.neekhar.pccontrol.core.ui.PcScaffold
import com.neekhar.pccontrol.core.ui.PcSwitch
import com.neekhar.pccontrol.core.ui.PcTone
import com.neekhar.pccontrol.core.ui.rememberAdaptiveHorizontalPadding

/** Label for a server's tool count: "32 tools", "Probing…" or "—". */
fun mcpToolLabel(server: McpServerInfo): String = when {
    server.toolCount != null -> "${server.toolCount} ${if (server.toolCount == 1) "tool" else "tools"}"
    server.probing -> "Probing…"
    else -> "—"
}

@Composable
fun McpServersScreen(
    viewModel: McpServersViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val listState = rememberLazyListState()

    LifecycleResumeEffect(viewModel) {
        viewModel.load()
        onPauseOrDispose { viewModel.onPause() }
    }

    val probing = state.refreshing || state.data?.probing == true
    PcScaffold(
        modifier = modifier,
        title = "MCP Servers",
        statusText = state.summary ?: if (state.loading) "Loading…" else null,
        statusTone = if (probing) PcTone.Faint else PcTone.Ok,
        showStatusDot = state.data != null,
        onBack = onBack,
        listState = listState,
        actions = {
            if (probing) {
                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        color = colors.textDim,
                        strokeWidth = 2.dp,
                    )
                }
            } else {
                PcIconButton(
                    icon = Icons.Rounded.Refresh,
                    contentDescription = "Re-probe tool counts",
                    tint = colors.textDim,
                    onClick = viewModel::refresh,
                )
            }
        },
    ) { innerPadding ->
        val windowInfo = LocalPcWindowInfo.current
        val isDesktop = windowInfo.isDesktopLayout
        val sidePad = rememberAdaptiveHorizontalPadding(
            maxWidth = if (isDesktop) 1040.dp else 720.dp,
            wideContent = isDesktop,
        )
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = sidePad,
                end = sidePad,
                top = innerPadding.calculateTopPadding(),
                bottom = PcDimens.Space8,
            ),
            verticalArrangement = Arrangement.spacedBy(PcDimens.Space3),
        ) {
            state.error?.let { err ->
                item(key = "error") {
                    PcErrorBanner(
                        title = "MCP servers",
                        message = err,
                        tone = PcTone.Bad,
                        actionLabel = "Dismiss",
                        onAction = viewModel::dismissError,
                    )
                }
            }
            val servers = state.data?.servers.orEmpty()
            when {
                state.data == null && state.loading -> item(key = "loading") {
                    Box(Modifier.fillMaxWidth().padding(vertical = PcDimens.Space8), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp), color = colors.textDim, strokeWidth = 2.dp)
                    }
                }
                state.data != null && servers.isEmpty() -> item(key = "empty") {
                    PcEmptyState(
                        icon = Icons.Rounded.Extension,
                        title = "No MCP servers",
                        body = "Add servers in T3 Code settings.",
                    )
                }
                servers.isNotEmpty() -> if (isDesktop && servers.size > 1) {
                    val pairs = servers.chunked(2)
                    items(count = pairs.size, key = { "mcp_row_${pairs[it].first().name}" }) { rowIdx ->
                        val pair = pairs[rowIdx]
                        val renderServerCard: @Composable (McpServerInfo) -> Unit = { server ->
                            val on = state.enabledOf(server)
                            PcListCard {
                                PcListRow(
                                    title = server.name,
                                    subtitleContent = {
                                        Text(
                                            text = server.summary.ifBlank { server.transport },
                                            color = colors.textFaint,
                                            style = type.caption,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    },
                                    trailingContent = {
                                        Text(
                                            text = mcpToolLabel(server),
                                            color = if (on) colors.textDim else colors.textFaint,
                                            style = type.caption.tabular(),
                                            maxLines = 1,
                                        )
                                        PcSwitch(
                                            checked = on,
                                            onCheckedChange = { viewModel.toggle(server.name, it) },
                                        )
                                    },
                                    showChevron = false,
                                    showDivider = false,
                                )
                            }
                        }
                        PcDesktopTwoColumnRow(
                            horizontalGap = 14.dp,
                            verticalGap = 12.dp,
                            left = { renderServerCard(pair[0]) },
                            right = {
                                if (pair.size > 1) {
                                    renderServerCard(pair[1])
                                }
                            },
                        )
                    }
                } else {
                    item(key = "servers") {
                        PcListCard {
                            servers.forEachIndexed { i, server ->
                                val on = state.enabledOf(server)
                                PcListRow(
                                    title = server.name,
                                    subtitleContent = {
                                        Text(
                                            text = server.summary.ifBlank { server.transport },
                                            color = colors.textFaint,
                                            style = type.caption,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    },
                                    trailingContent = {
                                        Text(
                                            text = mcpToolLabel(server),
                                            color = if (on) colors.textDim else colors.textFaint,
                                            style = type.caption.tabular(),
                                            maxLines = 1,
                                        )
                                        PcSwitch(
                                            checked = on,
                                            onCheckedChange = { viewModel.toggle(server.name, it) },
                                        )
                                    },
                                    showChevron = false,
                                    showDivider = i < servers.lastIndex,
                                )
                            }
                        }
                    }
                }
            }
            if (servers.isNotEmpty()) {
                item(key = "footer") {
                    Text(
                        text = "Changes apply on the next agent session or reconnect.",
                        color = colors.textFaint,
                        style = type.caption,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
            }
        }
    }
}
