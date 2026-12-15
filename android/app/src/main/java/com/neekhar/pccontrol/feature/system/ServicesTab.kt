package com.neekhar.pccontrol.feature.system

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.PcDimens
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.LocalPcWindowInfo
import com.neekhar.pccontrol.core.ui.PcStatusDot
import com.neekhar.pccontrol.core.ui.PcButtonVariant
import com.neekhar.pccontrol.core.ui.PcCard
import com.neekhar.pccontrol.core.ui.PcConfirmDialog
import com.neekhar.pccontrol.core.ui.PcContentCrossfade
import com.neekhar.pccontrol.core.ui.PcContextDropdownMenu
import com.neekhar.pccontrol.core.ui.PcContextMenuItem
import com.neekhar.pccontrol.core.ui.PcErrorBanner
import com.neekhar.pccontrol.core.ui.PcListCard
import com.neekhar.pccontrol.core.ui.PcListRow
import com.neekhar.pccontrol.core.ui.PcMotion
import com.neekhar.pccontrol.core.ui.PcPill
import com.neekhar.pccontrol.core.ui.PcSectionLabel
import com.neekhar.pccontrol.core.ui.PcTone
import com.neekhar.pccontrol.core.ui.pcHorizontalWheelScroll
import com.neekhar.pccontrol.core.ui.pcHoverHighlight
import com.neekhar.pccontrol.core.ui.pcPointerHand
import com.neekhar.pccontrol.core.ui.pcPressScale
import com.neekhar.pccontrol.core.ui.pcTextCursor
import com.neekhar.pccontrol.core.ui.rememberAdaptiveHorizontalPadding
import com.neekhar.pccontrol.core.ui.rememberReducedMotion
import com.neekhar.pccontrol.feature.home.PcFormatters

@Immutable
data class ServicesUiState(
    val health: HealthResponse? = null,
    val error: String? = null,
    val isRefreshing: Boolean = false,
    val filter: ServiceGroup = ServiceGroup.ALL,
    val catCamEnabled: Boolean = true,
) {
    val summaryTone: PcTone
        get() {
            val probs = health?.problems.orEmpty()
            return when {
                probs.any { it.severity == "bad" } -> PcTone.Bad
                probs.isNotEmpty() -> PcTone.Warn
                else -> PcTone.Ok
            }
        }

    val statusText: String?
        get() = health?.takeIf { it.ts > 0L }?.let { "Checked ${PcFormatters.formatClock(it.ts)}" }
}

@Suppress("UNUSED_PARAMETER")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServicesTab(
    state: ServicesUiState,
    onRefresh: () -> Unit,
    onSelectFilter: (ServiceGroup) -> Unit,
    onOpenServiceDetail: (String) -> Unit,
    onViewLogs: (String) -> Unit,
    onOpenDownloads: () -> Unit = {},
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    topPadding: Dp = 4.dp,
    selectedUnit: String? = null,
    horizontalPaddingOverride: Dp? = null,
    restartingUnits: Set<String> = emptySet(),
    onQuickServiceAction: ((unit: String, action: ServiceAction) -> Unit)? = null,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val context = LocalContext.current
    val windowInfo = LocalPcWindowInfo.current
    val h = state.health
    val pullState = rememberPullToRefreshState()
    val sidePad = horizontalPaddingOverride ?: rememberAdaptiveHorizontalPadding(maxWidth = 920.dp)

    var contextMenuUnit by remember { mutableStateOf<String?>(null) }
    var contextMenuAnchor by remember { mutableStateOf(Offset.Zero) }
    var pendingConfirm by remember { mutableStateOf<Pair<ServiceUnit, ServiceAction>?>(null) }
    var serviceSearchQuery by remember { mutableStateOf("") }

    val effectiveFilter = if (!state.catCamEnabled && state.filter == ServiceGroup.CAMS) {
        ServiceGroup.ALL
    } else {
        state.filter
    }

    val trimmedQuery = serviceSearchQuery.trim().lowercase()
    val allUnits = h?.services?.units.orEmpty()
    val matchesSearch: (ServiceUnit) -> Boolean = { svc ->
        trimmedQuery.isEmpty() ||
            svc.unit.lowercase().contains(trimmedQuery) ||
            ServiceHelpers.friendlyName(svc.unit).lowercase().contains(trimmedQuery) ||
            svc.description.lowercase().contains(trimmedQuery)
    }
    val reportedIssues = h?.problems.orEmpty().mapNotNull { it.unit }.toSet()
    val (rawIncidents, rawOtherUnits) = allUnits.filter { it.active != "active" }.partition {
        ServiceHelpers.needsAttention(it, reportedIssues)
    }
    val incidents = remember(rawIncidents, trimmedQuery) { rawIncidents.filter(matchesSearch) }
    val otherUnits = remember(rawOtherUnits, trimmedQuery) { rawOtherUnits.filter(matchesSearch) }
    val running = remember(allUnits, effectiveFilter, state.catCamEnabled, trimmedQuery) {
        ServiceHelpers.sortAndFilter(allUnits.filter { it.active == "active" }, effectiveFilter, state.catCamEnabled)
            .filter(matchesSearch)
    }

    val filterGroups = remember(state.catCamEnabled) {
        buildList {
            add(ServiceGroup.ALL)
            add(ServiceGroup.MEDIA)
            if (state.catCamEnabled) {
                add(ServiceGroup.CAMS)
            }
            add(ServiceGroup.AGENTS)
        }
    }

    PullToRefreshBox(
        isRefreshing = state.isRefreshing,
        onRefresh = onRefresh,
        state = pullState,
        indicator = {
            PullToRefreshDefaults.Indicator(
                state = pullState,
                isRefreshing = state.isRefreshing,
                containerColor = colors.surfaceRaised,
                color = colors.accent,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = if (topPadding > 4.dp) topPadding else 0.dp),
            )
        },
        modifier = modifier
            .fillMaxSize()
            .background(colors.bg),
    ) {
        PcContentCrossfade(
            targetState = h != null,
            durationMillis = PcMotion.CrossfadeSkeleton,
            label = "servicesContentCrossfade",
            modifier = Modifier.fillMaxSize(),
        ) { hasHealth ->
            if (!hasHealth) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(
                            start = sidePad,
                            end = sidePad,
                            top = topPadding,
                            bottom = PcDimens.Space8,
                        ),
                    verticalArrangement = Arrangement.spacedBy(PcDimens.Space4),
                ) {
                    if (state.error != null) {
                        PcErrorBanner(
                            title = "Can't reach the laptop",
                            message = state.error,
                            tone = PcTone.Bad,
                        )
                    } else {
                        PcCard {
                            Text(
                                text = "Checking services…",
                                color = colors.textDim,
                                style = type.body,
                            )
                        }
                    }
                }
                return@PcContentCrossfade
            }

            val health = h ?: return@PcContentCrossfade
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = sidePad,
                    end = sidePad,
                    top = topPadding,
                    bottom = PcDimens.Space8,
                ),
                verticalArrangement = Arrangement.spacedBy(PcDimens.Space6),
            ) {
                item(key = "summary") {
                    val otherProblems = health.problems.filterNot { problem ->
                        problem.kind == "service" && health.services.available && incidents.any { it.unit == problem.unit }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (state.error != null) {
                            PcErrorBanner(title = "Showing last check", message = state.error, tone = PcTone.Warn)
                        }
                        if (!health.services.available) {
                            UnavailableCard(label = "Services", error = health.services.error)
                        } else if (allUnits.isEmpty()) {
                            Text("No services reported", style = type.body, color = colors.textDim)
                        } else {
                            PcCard {
                                Text(
                                    "${allUnits.count { it.active == "active" }} of ${allUnits.size} running",
                                    style = type.collapsedTitle.tabular(),
                                    color = colors.text,
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    allUnits.forEach { service ->
                                        val color = when {
                                            service.active == "failed" -> colors.bad
                                            service in incidents -> colors.warn
                                            service.active == "active" -> colors.ok
                                            else -> colors.meterTrack
                                        }
                                        Box(Modifier.weight(1f).height(6.dp).background(color, CircleShape))
                                    }
                                }
                            }
                        }
                        if (otherProblems.isNotEmpty()) {
                            PcListCard {
                                otherProblems.forEachIndexed { index, problem ->
                                    val unit = problem.unit
                                    PcListRow(
                                        title = problem.title,
                                        subtitle = problem.detail,
                                        danger = problem.severity == "bad",
                                        showDivider = index < otherProblems.lastIndex,
                                        onClick = when {
                                            !unit.isNullOrBlank() -> ({ onOpenServiceDetail(unit) })
                                            problem.kind in setOf("downloads", "stalled", "arr") -> onOpenDownloads
                                            else -> null
                                        },
                                    )
                                }
                            }
                        }
                    }
                }

                if (health.services.available && allUnits.isNotEmpty()) {
                    if (!windowInfo.isCompact) {
                        item(key = "desktop_service_search") {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(38.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(colors.surface)
                                    .border(0.5.dp, colors.hairline, RoundedCornerShape(10.dp))
                                    .padding(horizontal = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Search,
                                    contentDescription = null,
                                    tint = colors.textFaint,
                                    modifier = Modifier.size(16.dp),
                                )
                                Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                                    if (serviceSearchQuery.isEmpty()) {
                                        Text(
                                            text = "Filter services…",
                                            color = colors.textFaint,
                                            style = type.caption,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    BasicTextField(
                                        value = serviceSearchQuery,
                                        onValueChange = { serviceSearchQuery = it },
                                        singleLine = true,
                                        textStyle = type.caption.copy(color = colors.text),
                                        cursorBrush = SolidColor(colors.accent),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .pcTextCursor(),
                                    )
                                }
                                if (serviceSearchQuery.isNotEmpty()) {
                                    IconButton(
                                        onClick = { serviceSearchQuery = "" },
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
                        }
                    }
                    val groups = listOf("Needs attention" to incidents, "Running" to running, "Other units" to otherUnits)
                    for ((heading, shownUnits) in groups) {
                        val isRunningList = heading == "Running"
                        if (!isRunningList && shownUnits.isEmpty()) continue
                        item(key = "services_$heading") {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                PcSectionLabel(label = heading, prominent = true)
                                if (isRunningList) {
                                    ServiceFilterChipRow(
                                        groups = filterGroups,
                                        selected = effectiveFilter,
                                        onSelect = onSelectFilter,
                                    )
                                }
                                PcListCard {
                                    if (shownUnits.isEmpty()) {
                                        Text(
                                            text = "No running services in this group.",
                                            color = colors.textFaint,
                                            style = type.caption,
                                            modifier = Modifier.padding(PcDimens.Space4),
                                        )
                                    } else {
                                        shownUnits.forEachIndexed { idx, svc ->
                                            val isTransitioning = svc.unit in restartingUnits ||
                                                ServiceHelpers.isTransitioning(svc.active, svc.sub)
                                            val tone = when (ServiceHelpers.tone(svc)) {
                                                ServiceTone.OK -> PcTone.Ok
                                                ServiceTone.BAD -> PcTone.Bad
                                                ServiceTone.WARN -> PcTone.Warn
                                                ServiceTone.DIM -> PcTone.Faint
                                            }
                                            val dotColor = when {
                                                isTransitioning -> colors.warn
                                                tone == PcTone.Ok -> colors.ok
                                                tone == PcTone.Bad -> colors.bad
                                                tone == PcTone.Warn -> colors.warn
                                                else -> colors.textFaint
                                            }
                                            val trailing = when {
                                                svc.unit in restartingUnits -> "restarting…"
                                                svc.active == "active" -> PcFormatters.formatServiceSince(svc.since)
                                                else -> ServiceHelpers.statusLabel(svc)
                                            }
                                            val isActive = svc.active == "active"
                                            val viewLogs = svc in incidents || svc.active == "inactive"
                                            val isProtected = ServiceHelpers.isProtectedUnit(svc.unit)
                                            Box(modifier = Modifier.fillMaxWidth()) {
                                                PcListRow(
                                                    title = ServiceHelpers.friendlyName(svc.unit),
                                                    subtitle = if (viewLogs) {
                                                        val status = when (svc.active) {
                                                            "failed" -> "Failed"
                                                            "inactive" -> if (svc in incidents) "Stopped" else "Inactive"
                                                            else -> ServiceHelpers.statusLabel(svc)
                                                        }
                                                        "$status · ${svc.unit}"
                                                    } else svc.description.takeIf { it.isNotBlank() },
                                                    leading = {
                                                        PcStatusDot(color = dotColor, size = 7.dp)
                                                    },
                                                    trailing = if (viewLogs) "View logs ›" else trailing.takeIf { it.isNotBlank() },
                                                    showChevron = !viewLogs && selectedUnit == null,
                                                    selected = selectedUnit == svc.unit,
                                                    showDivider = idx < shownUnits.lastIndex,
                                                    onClick = { if (viewLogs) onViewLogs(svc.unit) else onOpenServiceDetail(svc.unit) },
                                                    onLongClick = {
                                                        contextMenuAnchor = Offset(32f, 24f)
                                                        contextMenuUnit = svc.unit
                                                    },
                                                    onSecondaryClick = { offset ->
                                                        contextMenuAnchor = offset
                                                        contextMenuUnit = svc.unit
                                                    },
                                                )

                                                if (contextMenuUnit == svc.unit) {
                                                    PcContextDropdownMenu(
                                                        expanded = true,
                                                        onDismissRequest = { contextMenuUnit = null },
                                                        anchorOffset = contextMenuAnchor,
                                                        headerTitle = ServiceHelpers.friendlyName(svc.unit),
                                                        headerSubtitle = svc.unit,
                                                    ) {
                                                        PcContextMenuItem(
                                                            label = "Open details & logs",
                                                            icon = Icons.Rounded.OpenInNew,
                                                            onClick = {
                                                                contextMenuUnit = null
                                                                onOpenServiceDetail(svc.unit)
                                                            },
                                                        )
                                                        if (onQuickServiceAction != null) {
                                                            if (!isActive) {
                                                                PcContextMenuItem(
                                                                    label = "Start service",
                                                                    icon = Icons.Rounded.PlayArrow,
                                                                    iconTint = colors.accent,
                                                                    onClick = {
                                                                        contextMenuUnit = null
                                                                        onQuickServiceAction(svc.unit, ServiceAction.START)
                                                                    },
                                                                )
                                                            } else if (!isProtected) {
                                                                PcContextMenuItem(
                                                                    label = "Stop service",
                                                                    icon = Icons.Rounded.Stop,
                                                                    danger = true,
                                                                    onClick = {
                                                                        contextMenuUnit = null
                                                                        pendingConfirm = svc to ServiceAction.STOP
                                                                    },
                                                                )
                                                            }
                                                            PcContextMenuItem(
                                                                label = "Restart service",
                                                                icon = Icons.Rounded.RestartAlt,
                                                                onClick = {
                                                                    contextMenuUnit = null
                                                                    pendingConfirm = svc to ServiceAction.RESTART
                                                                },
                                                            )
                                                        }
                                                        PcContextMenuItem(
                                                            label = "Copy unit name",
                                                            icon = Icons.Rounded.ContentCopy,
                                                            onClick = {
                                                                contextMenuUnit = null
                                                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                                                cm?.setPrimaryClip(ClipData.newPlainText("Unit", svc.unit))
                                                            },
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
                }

                // 3. Jellyfin Active Streams
                item(key = "jellyfin_streams") {
                    JellyfinHealthSection(jellyfin = health.jellyfin)
                }
            }
        }
    }

    pendingConfirm?.let { (svc, action) ->
        val isStop = action == ServiceAction.STOP
        PcConfirmDialog(
            title = "${action.label} ${ServiceHelpers.friendlyName(svc.unit)}?",
            message = svc.description.takeIf { it.isNotBlank() }
                ?: if (isStop) "This will stop the systemd unit on the laptop." else "This will restart the systemd unit on the laptop.",
            confirmLabel = action.label,
            confirmVariant = if (isStop) PcButtonVariant.Danger else PcButtonVariant.Primary,
            onConfirm = {
                pendingConfirm = null
                onQuickServiceAction?.invoke(svc.unit, action)
            },
            onDismiss = { pendingConfirm = null },
        )
    }
}

@Composable
private fun ServiceFilterChipRow(
    groups: List<ServiceGroup>,
    selected: ServiceGroup,
    onSelect: (ServiceGroup) -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val reducedMotion = rememberReducedMotion()
    val scrollState = rememberScrollState()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .pcHorizontalWheelScroll(scrollState)
            .horizontalScroll(scrollState),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        groups.forEach { group ->
            val isSelected = group == selected
            val interactionSource = remember { MutableInteractionSource() }
            val chipBg by animateColorAsState(
                targetValue = if (isSelected) colors.accentSoft else colors.surface,
                animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                label = "serviceChipBg_${group.name}",
            )
            val chipBorder by animateColorAsState(
                targetValue = if (isSelected) colors.accent else colors.hairline,
                animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                label = "serviceChipBorder_${group.name}",
            )
            val chipFg by animateColorAsState(
                targetValue = if (isSelected) colors.accent else colors.textDim,
                animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                label = "serviceChipFg_${group.name}",
            )
            Box(
                modifier = Modifier
                    .defaultMinSize(minHeight = 36.dp)
                    .pcPressScale(interactionSource = interactionSource, pressedScale = 0.96f)
                    .clip(CircleShape)
                    .background(chipBg)
                    .border(
                        width = if (isSelected) 1.dp else 0.5.dp,
                        color = chipBorder,
                        shape = CircleShape,
                    )
                    .pcHoverHighlight(interactionSource = interactionSource)
                    .semantics { this.selected = isSelected }
                    .clickable(
                        role = Role.Tab,
                        interactionSource = interactionSource,
                        indication = ripple(),
                        onClick = { onSelect(group) },
                    )
                    .padding(horizontal = 14.dp, vertical = 7.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = group.label,
                    color = chipFg,
                    style = type.caption.copy(
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun UnavailableCard(label: String, error: String?) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    PcCard {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.CloudOff,
                contentDescription = null,
                tint = colors.textFaint,
                modifier = Modifier.size(20.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "$label unavailable",
                    color = colors.text,
                    style = type.cardTitle,
                )
                Text(
                    text = error?.takeIf { it.isNotBlank() } ?: "No answer from the laptop",
                    color = colors.textFaint,
                    style = type.caption,
                )
            }
        }
    }
}

@Composable
private fun JellyfinHealthSection(jellyfin: HealthJellyfin) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val trackColor = vitalsProgressTrackColor()
    Column(verticalArrangement = Arrangement.spacedBy(PcDimens.Space2)) {
        PcSectionLabel(label = "Jellyfin")
        when {
            !jellyfin.available -> UnavailableCard(label = "Jellyfin", error = jellyfin.error)
            jellyfin.streams.isEmpty() -> PcCard {
                Text(
                    text = "No one watching.",
                    color = colors.textFaint,
                    style = type.caption,
                )
            }
            else -> PcCard {
                jellyfin.streams.forEachIndexed { idx, stream ->
                    if (idx > 0) {
                        HorizontalDivider(
                            thickness = 0.5.dp,
                            color = colors.hairline,
                            modifier = Modifier.padding(vertical = 10.dp),
                        )
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Person,
                                contentDescription = null,
                                tint = colors.textDim,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = stream.user,
                                color = colors.text,
                                style = type.body.copy(fontWeight = FontWeight.Medium),
                            )
                            PcPill(
                                label = when (stream.method) {
                                    "transcode" -> "Transcode"
                                    "direct_stream" -> "Direct stream"
                                    else -> "Direct play"
                                },
                                tone = if (stream.method == "transcode") PcTone.Warn else PcTone.Ok,
                            )
                            if (stream.paused) {
                                PcPill(label = "Paused", tone = PcTone.Dim)
                            }
                        }
                        Text(
                            text = stream.title,
                            color = colors.text,
                            style = type.body,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (!stream.subtitle.isNullOrBlank()) {
                            Text(
                                text = stream.subtitle,
                                color = colors.textFaint,
                                style = type.caption,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (stream.progress != null) {
                            Spacer(modifier = Modifier.height(2.dp))
                            VitalsProgressBar(
                                percent = stream.progress * 100.0,
                                trackColor = trackColor,
                                fillColor = colors.textFaint,
                                height = 4.dp,
                            )
                        }
                    }
                }
            }
        }
    }
}
