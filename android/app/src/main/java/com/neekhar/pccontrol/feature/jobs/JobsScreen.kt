package com.neekhar.pccontrol.feature.jobs

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Verified
import androidx.compose.material.icons.rounded.Work
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.neekhar.pccontrol.core.theme.PcDimens
import com.neekhar.pccontrol.core.theme.PcTheme
import com.neekhar.pccontrol.core.theme.TabularNumStyle
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.LocalPcWindowInfo
import com.neekhar.pccontrol.core.ui.PcBannerVisibility
import com.neekhar.pccontrol.core.ui.PcBottomSheet
import com.neekhar.pccontrol.core.ui.PcButton
import com.neekhar.pccontrol.core.ui.PcButtonVariant
import com.neekhar.pccontrol.core.ui.PcCard
import com.neekhar.pccontrol.core.ui.PcConfirmDialog
import com.neekhar.pccontrol.core.ui.PcEmptyState
import com.neekhar.pccontrol.core.ui.PcErrorBanner
import com.neekhar.pccontrol.core.ui.PcFilterChip
import com.neekhar.pccontrol.core.ui.PcIconButton
import com.neekhar.pccontrol.core.ui.PcMeter
import com.neekhar.pccontrol.core.ui.PcPill
import com.neekhar.pccontrol.core.ui.PcScaffold
import com.neekhar.pccontrol.core.ui.PcSectionLabel
import com.neekhar.pccontrol.core.ui.PcTone
import com.neekhar.pccontrol.core.ui.PcTwoPaneLayout
import com.neekhar.pccontrol.core.ui.pcHorizontalWheelScroll
import com.neekhar.pccontrol.core.ui.rememberAdaptiveHorizontalPadding
import com.neekhar.pccontrol.feature.home.PcFormatters
import kotlinx.coroutines.delay
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** Number of LazyColumn items rendered above the first job card (see [JobsList]). */
private const val LEADING_LIST_ITEMS = 1

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun JobsScreen(
    viewModel: JobsViewModel,
    onBack: () -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val colors = PcTheme.colors
    val context = LocalContext.current
    val windowInfo = LocalPcWindowInfo.current
    val isDesktopMasterDetail = windowInfo.isDesktopLayout
    val listState = rememberLazyListState()
    val pullState = rememberPullToRefreshState()
    var pendingBlock by remember { mutableStateOf<JobSummary?>(null) }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val focusRequester = remember { FocusRequester() }

    LifecycleResumeEffect(viewModel) {
        viewModel.onResume()
        onPauseOrDispose { viewModel.onPause() }
    }

    LaunchedEffect(viewModel, context) {
        viewModel.pdfEvents.collect { ev ->
            val error = launchPdf(context, ev.file, ev.share)
            if (error != null) viewModel.reportMessage(error, isError = true)
        }
    }

    LaunchedEffect(Unit) {
        while (true) {
            delay(30_000L)
            nowMs = System.currentTimeMillis()
        }
    }

    val toast = state.toast
    LaunchedEffect(toast?.nonce) {
        if (toast != null) {
            delay(if (toast.isError) 4_500L else 3_000L)
            viewModel.dismissToast()
        }
    }

    // Keep the keyboard-selected row visible on DeX.
    LaunchedEffect(state.selectedId, isDesktopMasterDetail) {
        if (!isDesktopMasterDetail) return@LaunchedEffect
        val idx = state.jobs.indexOfFirst { it.id == state.selectedId }
        if (idx < 0) return@LaunchedEffect
        val target = idx + LEADING_LIST_ITEMS
        val visible = listState.layoutInfo.visibleItemsInfo
        val fullyVisible = visible.any { it.index == target } &&
            visible.firstOrNull()?.index != target && visible.lastOrNull()?.index != target
        if (!fullyVisible) listState.animateScrollToItem((target - 1).coerceAtLeast(0))
    }

    LaunchedEffect(isDesktopMasterDetail) {
        if (isDesktopMasterDetail) runCatching { focusRequester.requestFocus() }
    }

    val stats = state.stats
    val lastPollSec = parseIsoEpochSeconds(stats?.lastPollAt)
    val statusText = when {
        state.isPolling -> "Polling ATS…"
        state.unavailable -> "Job engine unavailable"
        state.listError != null && state.jobs.isEmpty() -> "Offline"
        stats != null -> buildString {
            append("${stats.compAligned ?: 0} comp-aligned")
            if (lastPollSec != null) {
                append(" · last polled ")
                append(PcFormatters.formatSeenAgo(lastPollSec, nowSeconds = nowMs / 1000.0))
            }
        }
        else -> "Loading…"
    }
    val statusTone = when {
        state.isPolling -> PcTone.Accent
        state.unavailable || (state.listError != null && state.jobs.isEmpty()) -> PcTone.Bad
        stats != null -> PcTone.Ok
        else -> PcTone.Faint
    }

    val openApply: (JobSummary) -> Unit = { job ->
        val url = job.apply
        if (url != null) onOpenExternalUrl(url) else viewModel.reportMessage("No apply link for this job", isError = true)
    }

    val detailContent: @Composable (Boolean) -> Unit = { embedded ->
        val summary = state.selectedSummary
        if (summary != null) {
            JobDetailContent(
                summary = summary,
                detail = state.selectedDetail,
                loading = state.detailLoading,
                error = state.detailError,
                busyAction = state.busyAction,
                inlineToast = if (embedded) null else toast,
                embeddedInPane = embedded,
                onOpenApply = { openApply(summary) },
                onTailor = { viewModel.tailorPdf(summary) },
                onOpenPdf = { share -> viewModel.openLatestPdf(share) },
                onSetStatus = { status -> viewModel.setStatus(summary, status) },
                onSkip = { viewModel.setStatus(summary, JobStatus.Skipped, advanceAfterSkip = isDesktopMasterDetail) },
                onBlock = { pendingBlock = summary },
                onSelectJob = viewModel::select,
                onClose = viewModel::closeDetail,
            )
        }
    }

    PcScaffold(
        modifier = modifier
            .then(
                if (isDesktopMasterDetail) {
                    Modifier
                        .onPreviewKeyEvent { event ->
                            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                            when (event.key) {
                                Key.J -> {
                                    viewModel.selectRelative(1)
                                    true
                                }
                                Key.K -> {
                                    viewModel.selectRelative(-1)
                                    true
                                }
                                Key.Escape -> {
                                    if (state.selectedId != null) {
                                        viewModel.closeDetail()
                                        true
                                    } else {
                                        false
                                    }
                                }
                                else -> false
                            }
                        }
                        .focusRequester(focusRequester)
                        .focusable()
                } else {
                    Modifier
                },
            ),
        title = "Jobs",
        statusText = statusText,
        statusTone = statusTone,
        showStatusDot = true,
        onBack = onBack,
        listState = listState,
        actions = {
            if (state.isPolling) {
                Box(modifier = Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = colors.accent,
                    )
                }
            } else {
                PcIconButton(
                    icon = Icons.Rounded.CloudSync,
                    contentDescription = "Poll ATS for new jobs",
                    tint = colors.textDim,
                    onClick = viewModel::startPoll,
                )
            }
            if (isDesktopMasterDetail) {
                PcIconButton(
                    icon = Icons.Rounded.Refresh,
                    contentDescription = "Refresh",
                    tint = colors.textDim,
                    enabled = !state.isRefreshing,
                    onClick = { viewModel.refresh() },
                )
            }
        },
        headerBottom = {
            JobsFilterRow(
                filters = state.filters,
                onToggleCompAligned = viewModel::toggleCompAligned,
                onToggleRemote = viewModel::toggleRemote,
                onToggleBengaluru = viewModel::toggleBengaluru,
                onToggleSaved = viewModel::toggleSaved,
                onToggleApplied = viewModel::toggleApplied,
            )
        },
    ) { innerPadding ->
        val topPad = innerPadding.calculateTopPadding()
        Box(modifier = Modifier.fillMaxSize()) {
            val listPane: @Composable (PaddingValues, Boolean) -> Unit = { contentPadding, highlightSelection ->
                PullToRefreshBox(
                    isRefreshing = state.isRefreshing,
                    onRefresh = { viewModel.refresh() },
                    state = pullState,
                    indicator = {
                        PullToRefreshDefaults.Indicator(
                            state = pullState,
                            isRefreshing = state.isRefreshing,
                            containerColor = colors.surfaceRaised,
                            color = colors.accent,
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = topPad),
                        )
                    },
                    modifier = Modifier.fillMaxSize(),
                ) {
                    JobsList(
                        state = state,
                        listState = listState,
                        contentPadding = contentPadding,
                        selectedId = if (highlightSelection) state.selectedId else null,
                        onSelect = viewModel::select,
                        onRetry = { viewModel.refresh() },
                        onClearFilters = {
                            if (state.filters.remote) viewModel.toggleRemote()
                            if (state.filters.bengaluru) viewModel.toggleBengaluru()
                            if (state.filters.saved) viewModel.toggleSaved()
                            if (state.filters.applied) viewModel.toggleApplied()
                        },
                    )
                }
            }

            if (isDesktopMasterDetail) {
                PcTwoPaneLayout(
                    listPaneWidth = if (windowInfo.isWideDesktop) 460.dp else 400.dp,
                    listPane = {
                        listPane(
                            PaddingValues(
                                start = PcDimens.ScreenPad,
                                end = PcDimens.ScreenPad,
                                top = topPad,
                                bottom = PcDimens.Space8,
                            ),
                            true,
                        )
                    },
                    detailPane = {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(top = topPad),
                        ) {
                            if (state.selectedSummary != null) {
                                detailContent(true)
                            } else {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(32.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    PcEmptyState(
                                        icon = Icons.Rounded.Work,
                                        title = "Select a job",
                                        body = "Pick a role on the left to see its fit breakdown, salary and JD. Use j / k to move.",
                                    )
                                }
                            }
                        }
                    },
                )
            } else {
                val sidePad = rememberAdaptiveHorizontalPadding(maxWidth = 760.dp)
                listPane(
                    PaddingValues(
                        start = sidePad,
                        end = sidePad,
                        top = topPad,
                        bottom = PcDimens.Space8,
                    ),
                    false,
                )
            }

            val showFloatingToast = toast != null && (isDesktopMasterDetail || state.selectedId == null)
            JobsToastPill(
                toast = toast,
                visible = showFloatingToast,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 20.dp),
            )
        }
    }

    if (state.selectedId != null && !isDesktopMasterDetail && state.selectedSummary != null) {
        PcBottomSheet(
            onDismissRequest = viewModel::closeDetail,
            contentPadding = PaddingValues(0.dp),
            desktopMaxWidth = 680.dp,
        ) {
            detailContent(false)
        }
    }

    val blockTarget = pendingBlock
    if (blockTarget != null) {
        val domain = blockTarget.companyDomain?.takeIf { it.isNotBlank() } ?: blockTarget.displayCompany
        PcConfirmDialog(
            title = "Block ${blockTarget.displayCompany}?",
            message = "Every open job at $domain will be skipped and the company is left out of future polls. Nothing is sent to the company.",
            confirmLabel = "Block company",
            confirmVariant = PcButtonVariant.Danger,
            confirmBusy = state.busyAction == JobsBusy.BLOCK,
            onConfirm = {
                viewModel.blockCompany(blockTarget)
                pendingBlock = null
            },
            onDismiss = { pendingBlock = null },
        )
    }
}

@Composable
private fun JobsFilterRow(
    filters: JobsFilters,
    onToggleCompAligned: () -> Unit,
    onToggleRemote: () -> Unit,
    onToggleBengaluru: () -> Unit,
    onToggleSaved: () -> Unit,
    onToggleApplied: () -> Unit,
) {
    val rowState = rememberLazyListState()
    LazyRow(
        state = rowState,
        modifier = Modifier
            .fillMaxWidth()
            .pcHorizontalWheelScroll(rowState),
        contentPadding = PaddingValues(horizontal = PcDimens.ScreenPad - 4.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        item(key = "comp") { PcFilterChip(label = "≥₹80L", selected = filters.compAligned, onClick = onToggleCompAligned) }
        item(key = "remote") { PcFilterChip(label = "Remote", selected = filters.remote, onClick = onToggleRemote) }
        item(key = "blr") { PcFilterChip(label = "Bengaluru", selected = filters.bengaluru, onClick = onToggleBengaluru) }
        item(key = "saved") { PcFilterChip(label = "Saved", selected = filters.saved, onClick = onToggleSaved) }
        item(key = "applied") { PcFilterChip(label = "Applied", selected = filters.applied, onClick = onToggleApplied) }
    }
}

@Composable
private fun JobsList(
    state: JobsUiState,
    listState: LazyListState,
    contentPadding: PaddingValues,
    selectedId: Long?,
    onSelect: (Long) -> Unit,
    onRetry: () -> Unit,
    onClearFilters: () -> Unit,
) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(PcDimens.Space2),
    ) {
        // Exactly LEADING_LIST_ITEMS item(s) before the job cards.
        item(key = "jobs_header") {
            Column(verticalArrangement = Arrangement.spacedBy(PcDimens.Space2)) {
                val listError = state.listError
                when {
                    state.unavailable -> PcEmptyState(
                        icon = Icons.Rounded.Work,
                        title = "Job engine unavailable",
                        body = listError ?: "The job-search engine on the laptop couldn't be loaded.",
                        action = { PcButton(label = "Retry", onClick = onRetry, variant = PcButtonVariant.Subtle, compact = true) },
                    )
                    listError != null -> PcErrorBanner(
                        title = "Couldn't load jobs",
                        message = listError,
                        actionLabel = "Retry",
                        onAction = onRetry,
                    )
                }
                if (!state.loaded && state.jobs.isEmpty() && listError == null) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 48.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp, color = colors.textDim)
                    }
                } else if (state.loaded && state.jobs.isEmpty() && listError == null && !state.unavailable) {
                    val f = state.filters
                    val narrowed = f.remote || f.bengaluru || f.saved || f.applied
                    if (narrowed) {
                        PcEmptyState(
                            icon = Icons.Rounded.Work,
                            title = "No jobs match",
                            body = "Try fewer filters.",
                            action = {
                                PcButton(
                                    label = "Clear filters",
                                    onClick = onClearFilters,
                                    variant = PcButtonVariant.Subtle,
                                    compact = true,
                                )
                            },
                        )
                    } else {
                        PcEmptyState(
                            icon = Icons.Rounded.Work,
                            title = "No jobs match",
                            body = "Poll the ATS boards to look for new roles.",
                        )
                    }
                } else if (state.jobs.isNotEmpty()) {
                    val total = state.total
                    Text(
                        text = if (total != null && total > state.jobs.size) {
                            "${state.jobs.size} of $total"
                        } else {
                            "${state.jobs.size} ${if (state.jobs.size == 1) "role" else "roles"}"
                        },
                        style = type.sectionLabel.tabular(),
                        color = colors.textDim,
                        modifier = Modifier.padding(start = 2.dp, top = 2.dp),
                    )
                }
            }
        }
        items(
            count = state.jobs.size,
            key = { "job_${state.jobs[it].id}" },
        ) { idx ->
            val job = state.jobs[idx]
            JobCard(
                job = job,
                selected = selectedId == job.id,
                onClick = { onSelect(job.id) },
            )
        }
    }
}

@Composable
private fun JobCard(
    job: JobSummary,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    val shape = RoundedCornerShape(PcDimens.RadiusLg)
    PcCard(
        modifier = if (selected) Modifier.border(1.dp, colors.textFaint, shape) else Modifier,
        contentPadding = PaddingValues(14.dp),
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            FitScoreBadge(score = job.score)
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = job.displayCompany,
                        style = type.caption.copy(fontWeight = FontWeight.Medium),
                        color = colors.textDim,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (job.similarCount > 0) {
                        Text(
                            text = "  (+${job.similarCount} similar)",
                            style = type.caption.tabular(),
                            color = colors.textFaint,
                            maxLines = 1,
                        )
                    }
                }
                Text(
                    text = job.displayTitle,
                    style = type.cardTitle,
                    color = colors.text,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (job.jobStatus != JobStatus.New) {
                JobStatusPill(status = job.jobStatus)
            }
        }
        Spacer(modifier = Modifier.height(10.dp))
        SalaryRow(job = job, prominent = false)
        val location = job.location?.takeIf { it.isNotBlank() }
        val remote = job.remoteLabel
        val stretch = job.stretch
        if (location != null || remote != null || stretch != null) {
            Spacer(modifier = Modifier.height(8.dp))
            JobMetaRow(location = location, remote = remote, stretch = stretch)
        }
    }
}

@Composable
private fun FitScoreBadge(score: Int, large: Boolean = false) {
    val colors = PcTheme.colors
    val (bg, fg) = when (fitScoreBand(score)) {
        0 -> colors.accentSoft to colors.accent
        1 -> colors.surfaceRaised to colors.text
        else -> colors.surfaceRaised to colors.textFaint
    }
    val size = if (large) 52.dp else 42.dp
    Box(
        modifier = Modifier
            .size(size)
            .clip(RoundedCornerShape(PcDimens.RadiusMd))
            .background(bg),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = score.toString(),
            color = fg,
            style = TabularNumStyle.copy(
                fontSize = if (large) 20.sp else 16.sp,
                fontWeight = FontWeight.SemiBold,
            ),
            maxLines = 1,
        )
    }
}

@Composable
private fun SalaryRow(job: JobSummary, prominent: Boolean) {
    val colors = PcTheme.colors
    val salary = job.salaryDisplay?.takeIf { it.isNotBlank() } ?: "Salary not listed"
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = salary,
            color = if (job.salaryDisplay.isNullOrBlank()) colors.textFaint else colors.text,
            style = TabularNumStyle.copy(
                fontSize = if (prominent) 17.sp else 14.5.sp,
                fontWeight = FontWeight.Medium,
            ),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        PcPill(
            label = job.salaryTag,
            tone = if (job.isVerifiedSalary) PcTone.Dim else PcTone.Faint,
            icon = if (job.isVerifiedSalary) Icons.Rounded.Verified else null,
        )
        val tier = job.tier
        if (tier != null) CompTierBox(tier = tier)
    }
}

@Composable
private fun CompTierBox(tier: String) {
    val colors = PcTheme.colors
    Box(
        modifier = Modifier
            .size(24.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(colors.surfaceRaised),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = tier,
            color = if (tier == "S" || tier == "A") colors.text else colors.textDim,
            style = TabularNumStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
            maxLines = 1,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun JobMetaRow(location: String?, remote: String?, stretch: String?) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (location != null) {
            Text(
                text = location,
                style = type.caption,
                color = colors.textDim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .widthIn(max = 220.dp)
                    .align(Alignment.CenterVertically),
            )
        }
        if (remote != null) PcPill(label = remote, tone = PcTone.Dim)
        if (stretch != null) PcPill(label = stretch, tone = PcTone.Warn)
    }
}

@Composable
private fun JobStatusPill(status: JobStatus) {
    val tone = when (status) {
        JobStatus.New -> PcTone.Faint
        JobStatus.Saved -> PcTone.Dim
        JobStatus.Applied -> PcTone.Dim
        JobStatus.Interviewing -> PcTone.Warn
        JobStatus.Offer -> PcTone.Ok
        JobStatus.Rejected -> PcTone.Bad
        JobStatus.Skipped -> PcTone.Faint
    }
    PcPill(label = status.label, tone = tone, showDot = status != JobStatus.Skipped)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun JobDetailContent(
    summary: JobSummary,
    detail: JobDetail?,
    loading: Boolean,
    error: String?,
    busyAction: String?,
    inlineToast: JobsToast?,
    embeddedInPane: Boolean,
    onOpenApply: () -> Unit,
    onTailor: () -> Unit,
    onOpenPdf: (share: Boolean) -> Unit,
    onSetStatus: (JobStatus) -> Unit,
    onSkip: () -> Unit,
    onBlock: () -> Unit,
    onSelectJob: (Long) -> Unit,
    onClose: () -> Unit,
) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    val scroll = rememberScrollState()
    val sidePad = if (embeddedInPane) 28.dp else PcDimens.ScreenPad
    val anyBusy = busyAction != null
    val latestPdf = detail?.extras?.latestPdf
    val jdBlocks = remember(detail?.extras?.jdText) { parseJdBlocks(detail?.extras?.jdText) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (embeddedInPane) Modifier.fillMaxSize() else Modifier)
            .verticalScroll(scroll)
            .padding(horizontal = sidePad)
            .padding(top = if (embeddedInPane) 8.dp else 4.dp, bottom = if (embeddedInPane) 40.dp else 24.dp)
            .then(if (embeddedInPane) Modifier.navigationBarsPadding() else Modifier),
        verticalArrangement = Arrangement.spacedBy(PcDimens.Space4),
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.Top,
        ) {
            FitScoreBadge(score = summary.score, large = true)
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = summary.displayCompany,
                    style = type.caption.copy(fontWeight = FontWeight.Medium),
                    color = colors.textDim,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = summary.displayTitle,
                    style = type.collapsedTitle.copy(fontSize = 20.sp, lineHeight = 26.sp),
                    color = colors.text,
                )
                if (!summary.department.isNullOrBlank()) {
                    Text(text = summary.department, style = type.caption, color = colors.textFaint, maxLines = 1)
                }
            }
            if (embeddedInPane) {
                PcIconButton(
                    icon = Icons.Rounded.Close,
                    contentDescription = "Close",
                    tint = colors.textDim,
                    iconSize = 18.dp,
                    visualSize = 32.dp,
                    onClick = onClose,
                )
            }
        }

        val location = summary.location?.takeIf { it.isNotBlank() }
        if (location != null || summary.remoteLabel != null || summary.stretch != null || summary.jobStatus != JobStatus.New) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (summary.jobStatus != JobStatus.New) JobStatusPill(status = summary.jobStatus)
                if (location != null) {
                    Text(
                        text = location,
                        style = type.caption,
                        color = colors.textDim,
                        modifier = Modifier.align(Alignment.CenterVertically),
                    )
                }
                summary.remoteLabel?.let { PcPill(label = it, tone = PcTone.Dim) }
                summary.stretch?.let { PcPill(label = it, tone = PcTone.Warn) }
            }
        }

        // Salary
        PcCard(contentPadding = PaddingValues(14.dp)) {
            Text(text = "Compensation", style = type.label, color = colors.textFaint)
            Spacer(modifier = Modifier.height(6.dp))
            SalaryRow(job = summary, prominent = true)
            if (summary.meetsCompFloor == false) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(text = "Below the ₹80L TC floor", style = type.caption, color = colors.warn)
            }
        }

        if (inlineToast != null) {
            PcErrorBanner(
                message = inlineToast.message,
                tone = if (inlineToast.isError) PcTone.Bad else PcTone.Ok,
            )
        }

        // Actions (never auto-apply: Open Apply only opens the external posting)
        Column(verticalArrangement = Arrangement.spacedBy(PcDimens.Space2)) {
            PcButton(
                label = "Open Apply ↗",
                onClick = onOpenApply,
                enabled = summary.apply != null,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(PcDimens.Space2),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PcButton(
                    label = when {
                        busyAction == JobsBusy.TAILOR -> "Tailoring…"
                        latestPdf != null -> "Re-tailor PDF"
                        else -> "Tailor PDF"
                    },
                    onClick = onTailor,
                    variant = PcButtonVariant.Subtle,
                    icon = Icons.Rounded.PictureAsPdf,
                    busy = busyAction == JobsBusy.TAILOR,
                    enabled = !anyBusy || busyAction == JobsBusy.TAILOR,
                    modifier = Modifier.weight(1f),
                )
                if (latestPdf != null) {
                    PcButton(
                        label = "Open PDF",
                        onClick = { onOpenPdf(false) },
                        variant = PcButtonVariant.Subtle,
                        busy = busyAction == JobsBusy.PDF_OPEN,
                        enabled = !anyBusy || busyAction == JobsBusy.PDF_OPEN,
                        modifier = Modifier.weight(1f),
                    )
                    PcIconButton(
                        icon = Icons.Rounded.Share,
                        contentDescription = "Share tailored PDF",
                        tint = colors.textDim,
                        enabled = !anyBusy,
                        containerColor = colors.surfaceRaised,
                        iconSize = 18.dp,
                        onClick = { onOpenPdf(true) },
                    )
                }
            }
            if (busyAction == JobsBusy.TAILOR) {
                Text(
                    text = "Building a tailored CV. This usually takes a few seconds.",
                    style = type.caption,
                    color = colors.textFaint,
                )
            } else if (latestPdf != null) {
                val pages = latestPdf.pageCount ?: 1
                Text(
                    text = listOfNotNull(
                        latestPdf.pdfName?.takeIf { it.isNotBlank() },
                        "$pages ${if (pages == 1) "page" else "pages"}",
                    ).joinToString(" · "),
                    style = type.caption.tabular(),
                    color = colors.textFaint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(PcDimens.Space2),
            ) {
                PcButton(
                    label = "Skip",
                    onClick = onSkip,
                    variant = PcButtonVariant.Subtle,
                    busy = busyAction == JobsBusy.status(JobStatus.Skipped),
                    enabled = !anyBusy && summary.jobStatus != JobStatus.Skipped,
                    modifier = Modifier.weight(1f),
                )
                PcButton(
                    label = "Block company",
                    onClick = onBlock,
                    variant = PcButtonVariant.Danger,
                    icon = Icons.Rounded.Block,
                    busy = busyAction == JobsBusy.BLOCK,
                    enabled = !anyBusy && !summary.companyDomain.isNullOrBlank(),
                    modifier = Modifier.weight(1f),
                )
            }
        }

        // Status selector
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            PcSectionLabel(label = "Status")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                JobStatus.entries.forEach { status ->
                    PcFilterChip(
                        label = status.label,
                        selected = summary.jobStatus == status,
                        enabled = !anyBusy || busyAction == JobsBusy.status(status),
                        onClick = { onSetStatus(status) },
                    )
                }
            }
        }

        if (loading && detail == null) {
            Box(modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp, color = colors.textDim)
            }
        }
        if (error != null && detail == null) {
            PcErrorBanner(title = "Couldn't load details", message = error)
        }

        // Fit breakdown
        val components = summary.components
        if (components.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(PcDimens.Space2)) {
                PcSectionLabel(label = "Fit breakdown")
                PcCard(contentPadding = PaddingValues(14.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        components.forEach { c -> ScoreComponentRow(component = c) }
                    }
                }
            }
        }

        val notes = summary.fitNotes?.split('|')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        if (notes.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                PcSectionLabel(label = "Fit notes")
                notes.forEach { line ->
                    Text(text = line, style = type.caption, color = colors.textDim)
                }
            }
        }

        if (summary.skills.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(PcDimens.Space2)) {
                PcSectionLabel(label = "Matched skills")
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    summary.skills.forEach { skill -> PcPill(label = skill, tone = PcTone.Dim) }
                }
            }
        }

        val similar = detail?.extras?.similarReqs.orEmpty()
        if (similar.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(PcDimens.Space2)) {
                PcSectionLabel(label = "Similar openings")
                PcCard(contentPadding = PaddingValues(0.dp)) {
                    similar.forEachIndexed { index, req ->
                        SimilarReqRow(
                            req = req,
                            showDivider = index < similar.lastIndex,
                            onClick = { onSelectJob(req.id) },
                        )
                    }
                }
            }
        }

        // Job description
        if (jdBlocks.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(PcDimens.Space2)) {
                PcSectionLabel(label = "Job description")
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    jdBlocks.forEach { block -> JdBlockText(block = block) }
                }
            }
        } else if (detail != null) {
            Text(text = "No job description captured.", style = type.caption, color = colors.textFaint)
        }
    }
}

@Composable
private fun ScoreComponentRow(component: JobScoreComponent) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    val value = component.value ?: 0.0
    val max = component.max ?: 0.0
    val min = component.min ?: 0.0
    val negative = value < 0.0
    val fraction = when {
        negative && min < 0.0 -> (abs(value) / abs(min)).toFloat()
        !negative && max > 0.0 -> (value / max).toFloat()
        else -> 0f
    }.coerceIn(0f, 1f)
    val fill = when {
        negative && fraction >= 0.5f -> colors.bad
        negative -> colors.warn
        else -> colors.text
    }
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = component.label ?: component.key.orEmpty(),
                style = type.caption,
                color = colors.textDim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = formatSigned(value),
                style = type.caption.copy(fontWeight = FontWeight.Medium).tabular(),
                color = if (negative) fill else colors.text,
            )
            if (!negative && max > 0.0) {
                Text(
                    text = " / ${formatPlain(max)}",
                    style = type.caption.tabular(),
                    color = colors.textFaint,
                )
            }
        }
        PcMeter(progress = fraction, thickness = 4.dp, color = fill)
    }
}

@Composable
private fun SimilarReqRow(req: JobSimilarReq, showDivider: Boolean, onClick: () -> Unit) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    val score = req.fitScore?.takeIf { it.isFinite() }?.roundToInt()
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = req.title?.takeIf { it.isNotBlank() } ?: "Untitled role",
                    style = type.body,
                    color = colors.text,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                val sub = listOfNotNull(req.location?.takeIf { it.isNotBlank() }, remoteTypeLabel(req.remoteType))
                if (sub.isNotEmpty()) {
                    Text(text = sub.joinToString(" · "), style = type.caption, color = colors.textFaint, maxLines = 1)
                }
            }
            if (score != null) {
                Text(text = score.toString(), style = type.caption.tabular(), color = colors.textDim)
            }
            PcButton(
                label = "View",
                onClick = onClick,
                variant = PcButtonVariant.Ghost,
                compact = true,
            )
        }
        if (showDivider) {
            HorizontalDivider(
                modifier = Modifier.padding(start = 14.dp),
                thickness = 0.5.dp,
                color = colors.hairline,
            )
        }
    }
}

@Composable
private fun JdBlockText(block: JdBlock) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    if (block.bullet) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(text = "•", style = type.body, color = colors.textFaint)
            Text(text = block.text, style = type.body, color = colors.textDim, modifier = Modifier.weight(1f))
        }
    } else {
        Text(text = block.text, style = type.body, color = colors.textDim)
    }
}

@Composable
private fun JobsToastPill(
    toast: JobsToast?,
    visible: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    var last by remember { mutableStateOf<JobsToast?>(null) }
    SideEffect { if (toast != null) last = toast }
    val shown = toast ?: last
    PcBannerVisibility(
        visible = visible,
        floatingBottom = true,
        label = "jobsToastPill",
        modifier = modifier,
    ) {
        if (shown != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .padding(horizontal = 24.dp)
                    .clip(RoundedCornerShape(PcDimens.RadiusPill))
                    .background(colors.surfaceRaised)
                    .border(0.5.dp, colors.hairline, RoundedCornerShape(PcDimens.RadiusPill))
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            ) {
                Icon(
                    imageVector = if (shown.isError) Icons.Rounded.Error else Icons.Rounded.Check,
                    contentDescription = null,
                    tint = if (shown.isError) colors.bad else colors.accent,
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    text = shown.message,
                    color = colors.text,
                    style = type.caption.copy(fontWeight = FontWeight.Medium),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private fun formatPlain(v: Double): String =
    if (abs(v - v.roundToInt()) < 0.05) v.roundToInt().toString() else String.format(Locale.US, "%.1f", v)

private fun formatSigned(v: Double): String = when {
    v > 0.0 -> "+${formatPlain(v)}"
    v < 0.0 -> "−${formatPlain(abs(v))}"
    else -> "0"
}

/** Opens (ACTION_VIEW) or shares (ACTION_SEND) a cached PDF via the app FileProvider. Returns an error message or null. */
private fun launchPdf(context: Context, file: File, share: Boolean): String? {
    val uri = runCatching {
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    }.getOrNull() ?: return "Couldn't open the PDF"
    val intent = if (share) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        Intent.createChooser(send, file.name)
    } else {
        Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/pdf")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
    if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    return try {
        context.startActivity(intent)
        null
    } catch (_: ActivityNotFoundException) {
        if (!share) launchPdf(context, file, share = true) else "No app can open PDFs"
    } catch (_: SecurityException) {
        "Couldn't open the PDF"
    }
}
