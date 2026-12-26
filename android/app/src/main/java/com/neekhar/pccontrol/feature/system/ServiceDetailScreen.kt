package com.neekhar.pccontrol.feature.system

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.neekhar.pccontrol.core.network.PcApiClient
import com.neekhar.pccontrol.core.storage.LocalCache
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.MonoTextStyle
import com.neekhar.pccontrol.core.theme.PcDimens
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.PcBannerVisibility
import com.neekhar.pccontrol.core.ui.PcButton
import com.neekhar.pccontrol.core.ui.PcButtonVariant
import com.neekhar.pccontrol.core.ui.PcCard
import com.neekhar.pccontrol.core.ui.PcConfirmDialog
import com.neekhar.pccontrol.core.ui.PcContentCrossfade
import com.neekhar.pccontrol.core.ui.PcErrorBanner
import com.neekhar.pccontrol.core.ui.PcKeyValueRow
import com.neekhar.pccontrol.core.ui.PcMotion
import com.neekhar.pccontrol.core.ui.PcPill
import com.neekhar.pccontrol.core.ui.PcScaffold
import com.neekhar.pccontrol.core.ui.PcStatusDot
import com.neekhar.pccontrol.core.ui.PcTone
import com.neekhar.pccontrol.core.ui.pcHorizontalWheelScroll
import com.neekhar.pccontrol.core.ui.pcPointerHand
import com.neekhar.pccontrol.core.ui.pcTextCursor
import com.neekhar.pccontrol.core.ui.rememberAdaptiveHorizontalPadding
import com.neekhar.pccontrol.core.ui.rememberReducedMotion
import com.neekhar.pccontrol.feature.home.PcFormatters

@Composable
fun ServiceDetailScreen(
    unit: String,
    api: PcApiClient,
    cache: LocalCache,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    embeddedInPane: Boolean = false,
    showLogs: Boolean = false,
    paneService: ServiceUnit? = null,
    paneVisible: Boolean = true,
    viewModel: ServiceDetailViewModel = viewModel(
        key = "service_detail_$unit",
        factory = ServiceDetailViewModel.factory(unit, api, cache),
    ),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    // The list already owns the services stream in a two-pane layout.
    LifecycleResumeEffect(viewModel, embeddedInPane, paneVisible) {
        if (paneVisible) {
            if (!embeddedInPane) viewModel.startStream()
            viewModel.refreshLogs()
        }
        onPauseOrDispose { viewModel.stopStream() }
    }

    androidx.compose.runtime.key(unit) {
        ServiceDetailScreenContent(
            state = if (embeddedInPane) state.copy(service = paneService) else state,
            onBack = onBack,
            onAction = viewModel::runAction,
            onRefreshLogs = viewModel::refreshLogs,
            onLogFilterChange = viewModel::setLogFilter,
            embeddedInPane = embeddedInPane,
            showLogs = showLogs,
            modifier = modifier,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ServiceDetailScreenContent(
    state: ServiceDetailUiState,
    onBack: () -> Unit,
    onAction: (ServiceAction) -> Unit,
    onRefreshLogs: () -> Unit,
    onLogFilterChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    embeddedInPane: Boolean = false,
    showLogs: Boolean = false,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val context = LocalContext.current
    // The journal follows the two error slots, metadata, and controls.
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = if (showLogs) 4 else 0)
    var pendingConfirmAction by remember { mutableStateOf<ServiceAction?>(null) }
    var copiedFeedback by remember { mutableStateOf(false) }
    val sidePad = if (embeddedInPane) PcDimens.ScreenPad else rememberAdaptiveHorizontalPadding(maxWidth = 920.dp)

    val svc = state.service
    val statusTone = when {
        svc?.active == "failed" -> PcTone.Bad
        svc?.active == "active" -> PcTone.Ok
        svc?.active in setOf("activating", "deactivating", "reloading") -> PcTone.Warn
        else -> PcTone.Faint
    }

    val statusText = buildString {
        append(svc?.active?.ifBlank { "unknown" } ?: "unknown")
        if (!svc?.enabled.isNullOrBlank()) {
            append(" · ${svc?.enabled}")
        }
    }

    val headerAlert = if (state.unit.isNotBlank() && (statusTone == PcTone.Bad || statusTone == PcTone.Warn)) {
        statusText
    } else {
        null
    }

    PcScaffold(
        title = if (state.unit.isBlank()) "Service" else state.displayName,
        statusText = headerAlert,
        statusTone = statusTone,
        showStatusDot = headerAlert != null,
        onBack = if (embeddedInPane) null else onBack,
        compactHeader = embeddedInPane,
        applyStatusBarPadding = !embeddedInPane,
        applyNavigationBarPadding = !embeddedInPane,
        showStatusBarScrim = !embeddedInPane,
        listState = listState,
        modifier = modifier,
    ) { innerPadding ->
        val topPad = innerPadding.calculateTopPadding()
        if (state.unit.isBlank()) {
            PcErrorBanner(
                title = "No service selected",
                tone = PcTone.Bad,
                modifier = Modifier.padding(
                    start = sidePad,
                    end = sidePad,
                    top = topPad,
                    bottom = 4.dp,
                ),
            )
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = sidePad,
                    end = sidePad,
                    top = topPad,
                    bottom = PcDimens.Space8,
                ),
                verticalArrangement = Arrangement.spacedBy(PcDimens.Space3),
            ) {
                item(key = "action_error") {
                    var lastActionError by remember { mutableStateOf(state.actionError) }
                    if (state.actionError != null) lastActionError = state.actionError
                    PcBannerVisibility(
                        visible = state.actionError != null,
                        label = "serviceActionErrorBanner",
                    ) {
                        PcErrorBanner(
                            title = "Action failed",
                            message = lastActionError,
                            tone = PcTone.Bad,
                        )
                    }
                }

                item(key = "logs_error") {
                    var lastLogsError by remember { mutableStateOf(state.logsError) }
                    if (state.logsError != null) lastLogsError = state.logsError
                    PcBannerVisibility(
                        visible = !showLogs && state.logsError != null,
                        label = "serviceLogsErrorBanner",
                    ) {
                        PcErrorBanner(
                            title = "Can't load logs",
                            message = lastLogsError,
                            tone = PcTone.Warn,
                        )
                    }
                }

                // Metadata + Controls (compact single desktop header when embedded in two-pane, stacked cards on mobile)
                if (embeddedInPane) {
                    item(key = "desktop_service_header") {
                        val isTransitioning = state.busyAction != null ||
                            ServiceHelpers.isTransitioning(svc?.active.orEmpty(), svc?.sub.orEmpty())
                        val dotColor = when {
                            isTransitioning -> colors.warn
                            svc?.active == "active" -> colors.ok
                            svc?.active == "failed" -> colors.bad
                            else -> colors.textFaint
                        }
                        val statusHeadline = when (state.busyAction) {
                            ServiceAction.RESTART -> "restarting…"
                            ServiceAction.START -> "starting…"
                            ServiceAction.STOP -> "stopping…"
                            null -> svc?.active?.ifBlank { "unknown" } ?: "unknown"
                        }
                        val runningFor = svc?.since?.takeIf { it.isNotBlank() }?.let { PcFormatters.formatServiceSince(it) }

                        PcCard {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    PcStatusDot(color = dotColor, size = 8.dp)
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Text(
                                                text = statusHeadline,
                                                color = colors.text,
                                                style = type.cardTitle.copy(fontWeight = FontWeight.SemiBold),
                                            )
                                            PcPill(
                                                label = svc?.enabled?.ifBlank { "static" } ?: "static",
                                                tone = if (svc?.enabled == "enabled") PcTone.Ok else PcTone.Dim,
                                            )
                                        }
                                        val subDesc = svc?.description?.takeIf { it.isNotBlank() }
                                            ?: svc?.sub?.takeIf { it.isNotBlank() }
                                        if (subDesc != null) {
                                            Text(
                                                text = subDesc,
                                                color = colors.textDim,
                                                style = type.caption,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        if (!state.isActive) {
                                            PcButton(
                                                label = "Start",
                                                onClick = { onAction(ServiceAction.START) },
                                                variant = PcButtonVariant.Primary,
                                                icon = Icons.Rounded.PlayArrow,
                                                busy = state.busyAction == ServiceAction.START,
                                                enabled = state.busyAction == null,
                                                compact = true,
                                            )
                                        } else if (!state.isProtected) {
                                            PcButton(
                                                label = "Stop",
                                                onClick = { pendingConfirmAction = ServiceAction.STOP },
                                                variant = PcButtonVariant.Danger,
                                                icon = Icons.Rounded.Stop,
                                                busy = state.busyAction == ServiceAction.STOP,
                                                enabled = state.busyAction == null,
                                                compact = true,
                                            )
                                        }
                                        PcButton(
                                            label = "Restart",
                                            onClick = { pendingConfirmAction = ServiceAction.RESTART },
                                            variant = if (state.isActive && state.isProtected) PcButtonVariant.Primary else PcButtonVariant.Subtle,
                                            icon = Icons.Rounded.RestartAlt,
                                            busy = state.busyAction == ServiceAction.RESTART,
                                            enabled = state.busyAction == null,
                                            compact = true,
                                        )
                                    }
                                }

                                val metaChips = buildList {
                                    if (!runningFor.isNullOrBlank()) add("Up $runningFor")
                                    if (svc != null && svc.pid > 0) add("PID ${svc.pid}")
                                    if (svc?.memory != null && svc.memory > 0L) add(PcFormatters.formatBytes(svc.memory, digits = 0))
                                    if (svc?.restarts != null && svc.restarts > 0) add("${svc.restarts} restarts")
                                    if (!svc?.type.isNullOrBlank()) add(svc!!.type)
                                    if (!svc?.result.isNullOrBlank() && svc?.result != "success") add("Result: ${svc!!.result}")
                                }
                                if (metaChips.isNotEmpty()) {
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        metaChips.forEach { chip ->
                                            PcPill(label = chip, tone = PcTone.Dim)
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else {
                // Metadata card
                item(key = "metadata") {
                    val isTransitioning = state.busyAction != null ||
                        ServiceHelpers.isTransitioning(svc?.active.orEmpty(), svc?.sub.orEmpty())
                    val dotColor = when {
                        isTransitioning -> colors.warn
                        svc?.active == "active" -> colors.ok
                        svc?.active == "failed" -> colors.bad
                        else -> colors.textFaint
                    }
                    val statusHeadline = when (state.busyAction) {
                        ServiceAction.RESTART -> "restarting…"
                        ServiceAction.START -> "starting…"
                        ServiceAction.STOP -> "stopping…"
                        null -> svc?.active?.ifBlank { "unknown" } ?: "unknown"
                    }

                    PcCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            PcStatusDot(color = dotColor, size = 8.dp)
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = statusHeadline,
                                    color = colors.text,
                                    style = type.cardTitle.copy(fontWeight = FontWeight.SemiBold),
                                )
                                val subDesc = svc?.sub?.takeIf { it.isNotBlank() }
                                    ?: svc?.description?.takeIf { it.isNotBlank() }
                                if (subDesc != null) {
                                    Text(
                                        text = subDesc,
                                        color = colors.textDim,
                                        style = type.caption,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            PcPill(
                                label = svc?.enabled?.ifBlank { "static" } ?: "static",
                                tone = if (svc?.enabled == "enabled") PcTone.Ok else PcTone.Dim,
                            )
                        }

                        Spacer(modifier = Modifier.height(10.dp))

                        val runningFor = svc?.since?.takeIf { it.isNotBlank() }?.let { PcFormatters.formatServiceSince(it) }
                        if (!runningFor.isNullOrBlank()) {
                            PcKeyValueRow(key = "Running for", value = runningFor)
                        }
                        if (svc != null && svc.pid > 0) {
                            PcKeyValueRow(key = "PID", value = svc.pid.toString(), mono = true)
                        }
                        if (svc?.memory != null && svc.memory > 0L) {
                            PcKeyValueRow(key = "Memory", value = PcFormatters.formatBytes(svc.memory, digits = 0))
                        }
                        if (svc?.restarts != null && svc.restarts > 0) {
                            PcKeyValueRow(key = "Restarts", value = svc.restarts.toString())
                        }
                        if (!svc?.type.isNullOrBlank()) {
                            PcKeyValueRow(key = "Type", value = svc?.type.orEmpty(), mono = true)
                        }
                        if (!svc?.result.isNullOrBlank() && svc?.result != "success") {
                            PcKeyValueRow(key = "Last result", value = svc?.result.orEmpty())
                        }
                    }
                }

                // Action Buttons (Start / Stop / Restart)
                item(key = "actions") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (!state.isActive) {
                            PcButton(
                                label = "Start",
                                onClick = { onAction(ServiceAction.START) },
                                variant = PcButtonVariant.Primary,
                                icon = Icons.Rounded.PlayArrow,
                                busy = state.busyAction == ServiceAction.START,
                                enabled = state.busyAction == null,
                                modifier = Modifier.weight(1f),
                            )
                        } else if (!state.isProtected) {
                            PcButton(
                                label = "Stop",
                                onClick = { pendingConfirmAction = ServiceAction.STOP },
                                variant = PcButtonVariant.Danger,
                                icon = Icons.Rounded.Stop,
                                busy = state.busyAction == ServiceAction.STOP,
                                enabled = state.busyAction == null,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        PcButton(
                            label = "Restart",
                            onClick = { pendingConfirmAction = ServiceAction.RESTART },
                            variant = if (state.isActive && state.isProtected) PcButtonVariant.Primary else PcButtonVariant.Subtle,
                            icon = Icons.Rounded.RestartAlt,
                            busy = state.busyAction == ServiceAction.RESTART,
                            enabled = state.busyAction == null,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                }

                // Journalctl Logs Viewer
                item(key = "logs") {
                    if (showLogs && state.logsError != null) {
                        PcErrorBanner(title = "Can't load logs", message = state.logsError, tone = PcTone.Warn)
                    }
                    val filtered = remember(state.logs, state.logFilter) { state.filteredLogs }
                    val totalLines = state.logs?.size ?: 0

                    PcCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = "Recent logs (journalctl)",
                                style = type.sectionLabel,
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                if (state.logs != null) {
                                    Text(
                                        text = if (state.logFilter.isNotBlank()) {
                                            "${filtered.size}/$totalLines"
                                        } else {
                                            "$totalLines lines"
                                        },
                                        color = colors.textFaint,
                                        style = type.micro.tabular(),
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        val text = filtered.joinToString("\n")
                                        if (text.isNotEmpty()) {
                                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                            cm?.setPrimaryClip(ClipData.newPlainText(state.displayName, text))
                                            copiedFeedback = true
                                        }
                                    },
                                    modifier = Modifier
                                        .size(32.dp)
                                        .pcPointerHand(),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.ContentCopy,
                                        contentDescription = "Copy logs",
                                        tint = if (copiedFeedback) colors.accent else colors.textDim,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        // Filter input
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(36.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(colors.surfaceRaised)
                                .border(0.5.dp, colors.hairline, RoundedCornerShape(10.dp))
                                .padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Search,
                                contentDescription = null,
                                tint = colors.textFaint,
                                modifier = Modifier.size(15.dp),
                            )
                            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                                if (state.logFilter.isEmpty()) {
                                    Text(
                                        text = "Filter log lines…",
                                        color = colors.textFaint,
                                        style = type.caption,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                BasicTextField(
                                    value = state.logFilter,
                                    onValueChange = onLogFilterChange,
                                    singleLine = true,
                                    textStyle = MonoTextStyle.copy(
                                        color = colors.text,
                                        fontSize = type.caption.fontSize,
                                        lineHeight = type.caption.lineHeight,
                                    ),
                                    cursorBrush = SolidColor(colors.accent),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .pcTextCursor(),
                                )
                            }
                            if (state.logFilter.isNotEmpty()) {
                                IconButton(
                                    onClick = { onLogFilterChange("") },
                                    modifier = Modifier
                                        .size(22.dp)
                                        .pcPointerHand(),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = "Clear filter",
                                        tint = colors.textDim,
                                        modifier = Modifier.size(14.dp),
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(10.dp))

                        // Scrollable monospace log console with soft crossfade and tail fade-in for newly appended lines
                        val hScroll = rememberScrollState()
                        val logDiff = remember(state.unit, state.logFilter) { ServiceLogDiffHolder() }
                        val (newTailCount, tailBatchId) = remember(filtered, state.unit, state.logFilter) {
                            val appended = ServiceHelpers.countNewlyAppendedLogLines(logDiff.lastLines, filtered)
                            if (appended > 0) {
                                logDiff.tailCount = appended
                                logDiff.batchId += 1
                            } else if (logDiff.lastLines != filtered) {
                                logDiff.tailCount = 0
                            }
                            logDiff.lastLines = filtered
                            logDiff.tailCount to logDiff.batchId
                        }
                        val hasLogContent = !state.logs.isNullOrEmpty() && filtered.isNotEmpty()
                        val logStyle = MonoTextStyle.copy(
                            fontSize = type.micro.fontSize,
                            lineHeight = type.caption.lineHeight,
                        )

                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 120.dp, max = if (embeddedInPane) 520.dp else 380.dp)
                                .clip(RoundedCornerShape(PcDimens.RadiusSm))
                                .background(colors.surfaceRaised)
                                .verticalScroll(rememberScrollState())
                                .pcHorizontalWheelScroll(hScroll)
                                .horizontalScroll(hScroll)
                                .padding(12.dp),
                        ) {
                            PcContentCrossfade(
                                targetState = hasLogContent,
                                durationMillis = PcMotion.CrossfadeSkeleton,
                                label = "serviceLogsCrossfade",
                            ) { populated ->
                                if (!populated) {
                                    val placeholder = when {
                                        state.logs == null && state.logsLoading -> "Loading logs…"
                                        state.logs == null -> "(no logs loaded)"
                                        filtered.isEmpty() && state.logFilter.isNotBlank() -> "(no matching log lines)"
                                        else -> "(no log lines)"
                                    }
                                    Text(
                                        text = placeholder,
                                        color = colors.textFaint,
                                        style = logStyle,
                                    )
                                } else {
                                    val safeTail = newTailCount.coerceIn(0, filtered.size)
                                    val stableLines = if (safeTail > 0) filtered.dropLast(safeTail) else filtered
                                    val tailLines = if (safeTail > 0) filtered.takeLast(safeTail) else emptyList()

                                    SelectionContainer {
                                        Column {
                                            if (stableLines.isNotEmpty()) {
                                                Text(
                                                    text = stableLines.joinToString("\n"),
                                                    color = colors.text,
                                                    style = logStyle,
                                                )
                                            }
                                            if (tailLines.isNotEmpty()) {
                                                AppendedLogLinesBlock(
                                                    batchId = tailBatchId,
                                                    text = tailLines.joinToString("\n"),
                                                    color = colors.text,
                                                    style = logStyle,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(10.dp))

                        PcButton(
                            label = "Refresh logs",
                            onClick = {
                                copiedFeedback = false
                                onRefreshLogs()
                            },
                            variant = PcButtonVariant.Subtle,
                            icon = Icons.Rounded.Refresh,
                            busy = state.logsLoading,
                            compact = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }

    pendingConfirmAction?.let { action ->
        val isStop = action == ServiceAction.STOP
        PcConfirmDialog(
            title = "${action.label} ${state.displayName}?",
            message = svc?.description?.takeIf { it.isNotBlank() }
                ?: if (isStop) "This will stop the systemd unit on the laptop." else "This will restart the systemd unit on the laptop.",
            confirmLabel = action.label,
            confirmVariant = if (isStop) PcButtonVariant.Danger else PcButtonVariant.Primary,
            onConfirm = {
                pendingConfirmAction = null
                onAction(action)
            },
            onDismiss = { pendingConfirmAction = null },
        )
    }
}

private class ServiceLogDiffHolder {
    var lastLines: List<String> = emptyList()
    var tailCount: Int = 0
    var batchId: Int = 0
}

@Composable
private fun AppendedLogLinesBlock(
    batchId: Int,
    text: String,
    color: androidx.compose.ui.graphics.Color,
    style: androidx.compose.ui.text.TextStyle,
) {
    val reducedMotion = rememberReducedMotion()
    val density = LocalDensity.current
    val slidePx = remember(density) { with(density) { 4.dp.toPx() } }
    val progress = remember(batchId) { Animatable(if (reducedMotion) 1f else 0f) }

    LaunchedEffect(batchId, reducedMotion) {
        if (reducedMotion) {
            progress.snapTo(1f)
        } else {
            progress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = PcMotion.FadeStandard, easing = PcMotion.EaseOut),
            )
        }
    }

    Text(
        text = text,
        color = color,
        style = style,
        modifier = Modifier.graphicsLayer {
            val p = progress.value
            alpha = p
            translationY = (1f - p) * slidePx
        },
    )
}
