package com.neekhar.pccontrol.feature.system

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.neekhar.pccontrol.core.network.PcApiClient
import com.neekhar.pccontrol.core.storage.LocalCache
import com.neekhar.pccontrol.core.theme.PcDimens
import com.neekhar.pccontrol.core.ui.AdaptiveLayoutMetrics
import com.neekhar.pccontrol.core.ui.LocalPcWindowInfo
import com.neekhar.pccontrol.core.ui.PcEmptyState
import com.neekhar.pccontrol.core.ui.PcScaffold
import com.neekhar.pccontrol.core.ui.PcSegmentOption
import com.neekhar.pccontrol.core.ui.PcSegmentedControl
import com.neekhar.pccontrol.core.ui.PcTone
import com.neekhar.pccontrol.core.ui.PcTwoPaneLayout
import com.neekhar.pccontrol.core.ui.pcDesktopSegmentedWidth
import java.net.URLEncoder
import kotlinx.coroutines.launch

fun resolveSystemTab(raw: String?): SystemTab = when (raw?.lowercase()) {
    "services", "health" -> SystemTab.SERVICES
    else -> SystemTab.VITALS
}

@Composable
fun SystemScreen(
    api: PcApiClient,
    cache: LocalCache,
    onOpenServiceDetail: (String) -> Unit,
    onViewLogs: (String) -> Unit,
    onOpenDownloads: () -> Unit,
    initialTab: String? = null,
    modifier: Modifier = Modifier,
    vitalsViewModel: VitalsViewModel = viewModel(factory = VitalsViewModel.factory(api, cache)),
    servicesViewModel: ServicesViewModel = viewModel(factory = ServicesViewModel.factory(api, cache)),
) {
    val vitalsState by vitalsViewModel.uiState.collectAsStateWithLifecycle()
    val servicesState by servicesViewModel.uiState.collectAsStateWithLifecycle()
    val windowInfo = LocalPcWindowInfo.current
    val scope = rememberCoroutineScope()
    var selectedServiceUnit by rememberSaveable { mutableStateOf<String?>(null) }
    var restartingUnits by remember { mutableStateOf(emptySet<String>()) }

    val quickServiceAction: (String, ServiceAction) -> Unit = remember(api, servicesViewModel) {
        { unit, action ->
            restartingUnits = restartingUnits + unit
            scope.launch {
                try {
                    val encoded = URLEncoder.encode(unit, "UTF-8")
                    api.postJson<Unit>(
                        pathOrUrl = "/pc/api/services/$encoded/${action.pathSegment}",
                        bodyJson = "{}",
                    )
                } finally {
                    restartingUnits = restartingUnits - unit
                }
            }
        }
    }

    val resolvedInitial = remember(initialTab) { resolveSystemTab(initialTab) }
    val pagerState = rememberPagerState(
        initialPage = resolvedInitial.ordinal,
        pageCount = { SystemTab.entries.size },
    )
    val vitalsListState = rememberLazyListState()
    val servicesListState = rememberLazyListState()

    LaunchedEffect(initialTab) {
        if (!initialTab.isNullOrBlank()) {
            val targetPage = resolveSystemTab(initialTab).ordinal
            if (pagerState.currentPage != targetPage) {
                pagerState.animateScrollToPage(targetPage)
            }
        }
    }

    val currentTab = SystemTab.entries[pagerState.currentPage]
    val activeListState = if (currentTab == SystemTab.VITALS) vitalsListState else servicesListState

    // Lifecycle-aware polling: only poll the visible tab while the screen is RESUMED.
    LifecycleResumeEffect(vitalsViewModel, servicesViewModel, currentTab) {
        if (currentTab == SystemTab.VITALS) {
            vitalsViewModel.startPolling()
        } else {
            servicesViewModel.startPolling()
        }
        onPauseOrDispose {
            vitalsViewModel.stopPolling()
            servicesViewModel.stopPolling()
        }
    }

    val headerStatusTone = when (currentTab) {
        SystemTab.VITALS -> vitalsState.statusTone
        SystemTab.SERVICES -> servicesState.summaryTone
    }
    val headerStatusText = when (currentTab) {
        SystemTab.VITALS -> vitalsState.statusText
        SystemTab.SERVICES -> servicesState.statusText
    }.takeIf { currentTab == SystemTab.VITALS || headerStatusTone == PcTone.Bad || headerStatusTone == PcTone.Warn }

    val segmentOptions = remember {
        listOf(
            PcSegmentOption(SystemTab.VITALS, SystemTab.VITALS.label),
            PcSegmentOption(SystemTab.SERVICES, SystemTab.SERVICES.label),
        )
    }

    PcScaffold(
        title = "System",
        statusText = headerStatusText,
        statusTone = headerStatusTone,
        showStatusDot = headerStatusText != null,
        headerBottom = {
            PcSegmentedControl(
                options = segmentOptions,
                selected = currentTab,
                onSelect = { tab ->
                    scope.launch {
                        pagerState.animateScrollToPage(tab.ordinal)
                    }
                },
                modifier = Modifier
                    .padding(
                        start = PcDimens.ScreenPad,
                        end = PcDimens.ScreenPad,
                        top = 8.dp,
                        bottom = 2.dp,
                    )
                    .pcDesktopSegmentedWidth(340.dp),
            )
        },
        listState = activeListState,
        applyNavigationBarPadding = false,
        modifier = modifier,
    ) { innerPadding ->
        val topPad = innerPadding.calculateTopPadding()
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize(),
        ) { page ->
            when (SystemTab.entries[page]) {
                SystemTab.VITALS -> VitalsTab(
                    state = vitalsState,
                    onToggleProcesses = vitalsViewModel::toggleProcesses,
                    onProcessQueryChange = vitalsViewModel::setProcessQuery,
                    onSelectSort = vitalsViewModel::selectSort,
                    listState = vitalsListState,
                    topPadding = topPad,
                )
                SystemTab.SERVICES -> {
                    if (windowInfo.useTwoPane) {
                        val availableUnits = servicesState.health?.services?.units.orEmpty()
                        val defaultUnit = remember(availableUnits, servicesState.filter, servicesState.catCamEnabled) {
                            ServiceHelpers.sortAndFilter(availableUnits, servicesState.filter, servicesState.catCamEnabled)
                                .firstOrNull()?.unit
                        }
                        val effectiveSelected = selectedServiceUnit?.takeIf { u ->
                            availableUnits.isEmpty() || availableUnits.any { it.unit == u }
                        } ?: defaultUnit
                        val listWidth = AdaptiveLayoutMetrics.listPaneWidthDp(
                            totalWidthDp = windowInfo.contentWidthDp,
                            minDp = 320,
                            maxDp = 420,
                            fraction = 0.38f,
                        ).dp

                        PcTwoPaneLayout(
                            listPaneWidth = listWidth,
                            listPane = {
                                ServicesTab(
                                    state = servicesState,
                                    onRefresh = servicesViewModel::refresh,
                                    onSelectFilter = servicesViewModel::selectFilter,
                                    onViewLogs = onViewLogs,
                                    onOpenServiceDetail = { unit -> selectedServiceUnit = unit },
                                    onOpenDownloads = onOpenDownloads,
                                    listState = servicesListState,
                                    topPadding = topPad,
                                    selectedUnit = effectiveSelected,
                                    horizontalPaddingOverride = PcDimens.ScreenPad,
                                    restartingUnits = restartingUnits,
                                    onQuickServiceAction = quickServiceAction,
                                )
                            },
                            detailPane = {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(top = topPad),
                                ) {
                                    if (!effectiveSelected.isNullOrBlank()) {
                                        ServiceDetailScreen(
                                            unit = effectiveSelected,
                                            api = api,
                                            cache = cache,
                                            onBack = {},
                                            embeddedInPane = true,
                                            paneVisible = currentTab == SystemTab.SERVICES,
                                            paneService = availableUnits.firstOrNull { it.unit == effectiveSelected },
                                        )
                                    } else {
                                        Box(
                                            modifier = Modifier.fillMaxSize(),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            PcEmptyState(
                                                icon = Icons.Rounded.Dns,
                                                title = "Select a service",
                                                body = "Choose a systemd unit on the left to inspect its status and logs.",
                                            )
                                        }
                                    }
                                }
                            },
                        )
                    } else {
                        ServicesTab(
                            state = servicesState,
                            onRefresh = servicesViewModel::refresh,
                            onSelectFilter = servicesViewModel::selectFilter,
                            onViewLogs = onViewLogs,
                            onOpenServiceDetail = onOpenServiceDetail,
                            onOpenDownloads = onOpenDownloads,
                            listState = servicesListState,
                            topPadding = topPad,
                            restartingUnits = restartingUnits,
                            onQuickServiceAction = quickServiceAction,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Standalone Vitals screen wrapper for direct deep-link / stack navigation (`PcRoute.Vitals`).
 */
@Composable
fun VitalsScreen(
    api: PcApiClient,
    cache: LocalCache,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: VitalsViewModel = viewModel(factory = VitalsViewModel.factory(api, cache)),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()

    LifecycleResumeEffect(viewModel) {
        viewModel.startPolling()
        onPauseOrDispose { viewModel.stopPolling() }
    }

    PcScaffold(
        title = "Vitals",
        statusText = state.statusText,
        statusTone = state.statusTone,
        showStatusDot = state.statusText != null,
        onBack = onBack,
        listState = listState,
        modifier = modifier,
    ) { innerPadding ->
        VitalsTab(
            state = state,
            onToggleProcesses = viewModel::toggleProcesses,
            onProcessQueryChange = viewModel::setProcessQuery,
            onSelectSort = viewModel::selectSort,
            listState = listState,
            topPadding = innerPadding.calculateTopPadding(),
            modifier = Modifier.fillMaxSize(),
        )
    }
}

/**
 * Standalone Services screen wrapper for direct deep-link / stack navigation (`PcRoute.Services`).
 */
@Composable
fun ServicesScreen(
    api: PcApiClient,
    cache: LocalCache,
    onBack: () -> Unit,
    onOpenServiceDetail: (String) -> Unit,
    onViewLogs: (String) -> Unit,
    onOpenDownloads: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: ServicesViewModel = viewModel(factory = ServicesViewModel.factory(api, cache)),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val windowInfo = LocalPcWindowInfo.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    var selectedServiceUnit by rememberSaveable { mutableStateOf<String?>(null) }
    var restartingUnits by remember { mutableStateOf(emptySet<String>()) }

    val quickServiceAction: (String, ServiceAction) -> Unit = remember(api, viewModel) {
        { unit, action ->
            restartingUnits = restartingUnits + unit
            scope.launch {
                try {
                    val encoded = URLEncoder.encode(unit, "UTF-8")
                    api.postJson<Unit>(
                        pathOrUrl = "/pc/api/services/$encoded/${action.pathSegment}",
                        bodyJson = "{}",
                    )
                } finally {
                    restartingUnits = restartingUnits - unit
                }
            }
        }
    }

    LifecycleResumeEffect(viewModel) {
        viewModel.startPolling()
        onPauseOrDispose { viewModel.stopPolling() }
    }

    val servicesWarnText = state.statusText.takeIf {
        state.summaryTone == PcTone.Bad || state.summaryTone == PcTone.Warn
    }

    PcScaffold(
        title = "Services",
        statusText = servicesWarnText,
        statusTone = state.summaryTone,
        showStatusDot = servicesWarnText != null,
        onBack = onBack,
        listState = listState,
        modifier = modifier,
    ) { innerPadding ->
        val topPad = innerPadding.calculateTopPadding()
        if (windowInfo.useTwoPane) {
            val availableUnits = state.health?.services?.units.orEmpty()
            val defaultUnit = remember(availableUnits, state.filter, state.catCamEnabled) {
                ServiceHelpers.sortAndFilter(availableUnits, state.filter, state.catCamEnabled)
                    .firstOrNull()?.unit
            }
            val effectiveSelected = selectedServiceUnit?.takeIf { u ->
                availableUnits.isEmpty() || availableUnits.any { it.unit == u }
            } ?: defaultUnit
            val listWidth = AdaptiveLayoutMetrics.listPaneWidthDp(
                totalWidthDp = windowInfo.contentWidthDp,
                minDp = 320,
                maxDp = 420,
                fraction = 0.38f,
            ).dp

            PcTwoPaneLayout(
                listPaneWidth = listWidth,
                listPane = {
                    ServicesTab(
                        state = state,
                        onRefresh = viewModel::refresh,
                        onSelectFilter = viewModel::selectFilter,
                        onViewLogs = onViewLogs,
                        onOpenServiceDetail = { unit -> selectedServiceUnit = unit },
                        onOpenDownloads = onOpenDownloads,
                        listState = listState,
                        topPadding = topPad,
                        selectedUnit = effectiveSelected,
                        horizontalPaddingOverride = PcDimens.ScreenPad,
                        restartingUnits = restartingUnits,
                        onQuickServiceAction = quickServiceAction,
                    )
                },
                detailPane = {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(top = topPad),
                    ) {
                        if (!effectiveSelected.isNullOrBlank()) {
                            ServiceDetailScreen(
                                unit = effectiveSelected,
                                api = api,
                                cache = cache,
                                onBack = {},
                                embeddedInPane = true,
                                paneService = availableUnits.firstOrNull { it.unit == effectiveSelected },
                            )
                        } else {
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center,
                            ) {
                                PcEmptyState(
                                    icon = Icons.Rounded.Dns,
                                    title = "Select a service",
                                    body = "Choose a systemd unit on the left to inspect its status and logs.",
                                )
                            }
                        }
                    }
                },
            )
        } else {
            ServicesTab(
                state = state,
                onRefresh = viewModel::refresh,
                onSelectFilter = viewModel::selectFilter,
                onViewLogs = onViewLogs,
                onOpenServiceDetail = onOpenServiceDetail,
                onOpenDownloads = onOpenDownloads,
                listState = listState,
                topPadding = topPad,
                restartingUnits = restartingUnits,
                onQuickServiceAction = quickServiceAction,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}
