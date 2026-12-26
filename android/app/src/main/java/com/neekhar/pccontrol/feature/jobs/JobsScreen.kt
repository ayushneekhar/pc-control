package com.neekhar.pccontrol.feature.jobs

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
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
import androidx.compose.foundation.layout.width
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
import androidx.compose.material.icons.rounded.CalendarToday
import androidx.compose.material.icons.rounded.ChatBubble
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.Group
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.SwapHoriz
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
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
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
import com.neekhar.pccontrol.core.ui.PcContextDropdownMenu
import com.neekhar.pccontrol.core.ui.PcContextMenuItem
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
import com.neekhar.pccontrol.feature.chat.ChatJobAttachment
import com.neekhar.pccontrol.feature.home.PcFormatters
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/** Number of LazyColumn items rendered above the first job card (see [JobsList]). */
private const val LEADING_LIST_ITEMS = 1

/** Vertical gap between sections of the job detail column. */
private val DETAIL_SECTION_GAP = 20.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun JobsScreen(
    viewModel: JobsViewModel,
    onBack: (() -> Unit)?,
    onOpenExternalUrl: (String) -> Unit,
    modifier: Modifier = Modifier,
    initialProfile: String? = null,
    initialJobId: Long? = null,
    defaultProfile: String = JobsProfileIds.DEFAULT,
    canSwitchProfiles: Boolean = true,
    onAskInChat: ((ChatJobAttachment) -> Unit)? = null,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val colors = PcTheme.colors
    val context = LocalContext.current
    val windowInfo = LocalPcWindowInfo.current
    val isDesktopMasterDetail = windowInfo.isDesktopLayout
    val listState = rememberLazyListState()
    val pullState = rememberPullToRefreshState()
    var pendingBlock by remember { mutableStateOf<JobSummary?>(null) }
    var overflowExpanded by remember { mutableStateOf(false) }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(viewModel, defaultProfile, canSwitchProfiles) {
        viewModel.configureUserScope(
            defaultProfile = defaultProfile,
            canSwitchProfiles = canSwitchProfiles,
        )
    }

    LifecycleResumeEffect(viewModel) {
        viewModel.onResume()
        onPauseOrDispose { viewModel.onPause() }
    }

    // Apply the route / deep-link profile once per route value; a later manual switch survives
    // configuration changes because this flag is saved with the back-stack entry.
    var initialProfileApplied by rememberSaveable(initialProfile, defaultProfile, canSwitchProfiles) { mutableStateOf(false) }
    LaunchedEffect(viewModel, initialProfile, defaultProfile, canSwitchProfiles) {
        if (!initialProfileApplied) {
            viewModel.applyInitialProfile(if (canSwitchProfiles) initialProfile else defaultProfile)
            initialProfileApplied = true
        }
    }

    var initialJobApplied by rememberSaveable(initialProfile, initialJobId, defaultProfile, canSwitchProfiles) {
        mutableStateOf(false)
    }
    LaunchedEffect(viewModel, initialProfile, initialJobId, defaultProfile, canSwitchProfiles) {
        if (!initialJobApplied && initialJobId != null && initialJobId > 0L) {
            val targetProfile = if (canSwitchProfiles) initialProfile else defaultProfile
            viewModel.openJob(profile = targetProfile, jobId = initialJobId)
            initialJobApplied = true
        }
    }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(viewModel, context) {
        viewModel.pdfEvents.collect { ev ->
            val error = launchPdf(context, ev.file, ev.share)
            if (error != null) viewModel.reportMessage(error, isError = true)
        }
    }

    LaunchedEffect(lifecycle, viewModel) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                nowMs = System.currentTimeMillis()
                delay(30_000L)
            }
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
    val selectedIndex = remember(state.selectedId, state.jobs, isDesktopMasterDetail) {
        if (!isDesktopMasterDetail || state.selectedId == null) -1
        else state.jobs.indexOfFirst { it.id == state.selectedId }
    }
    LaunchedEffect(state.selectedId, selectedIndex) {
        if (selectedIndex < 0) return@LaunchedEffect
        val target = selectedIndex + LEADING_LIST_ITEMS
        val layout = listState.layoutInfo
        val row = layout.visibleItemsInfo.firstOrNull { it.index == target }
        if (row == null || row.offset < layout.viewportStartOffset ||
            row.offset + row.size > layout.viewportEndOffset
        ) {
            listState.animateScrollToItem(target)
        }
    }

    LaunchedEffect(isDesktopMasterDetail) {
        if (isDesktopMasterDetail) runCatching { focusRequester.requestFocus() }
    }

    val stats = state.stats
    val isLaw = state.isLaw
    val isAdminPeekingOther = state.canSwitchProfiles && state.profileId != state.defaultProfileId
    val lastPollSec = parseIsoEpochSeconds(stats?.lastPollAt)
    val baseStatusText = when {
        state.isPolling -> if (isLaw) "Polling law sources…" else "Polling ATS…"
        state.unavailable -> if (isLaw) "Law engine not running" else "Job engine unavailable"
        state.listError != null && state.jobs.isEmpty() -> "Offline"
        stats != null -> buildString {
            if (isLaw) {
                val total = stats.total ?: 0
                append("$total ${if (total == 1) "role" else "roles"}")
            } else {
                append("${stats.compAligned ?: 0} comp-aligned")
            }
            if (lastPollSec != null) {
                append(" · last polled ")
                append(PcFormatters.formatSeenAgo(lastPollSec, nowSeconds = nowMs / 1000.0))
            }
        }
        else -> "Loading…"
    }
    val statusText = if (isAdminPeekingOther) {
        "${state.activeProfile.displayLabel} (Law) · $baseStatusText"
    } else {
        baseStatusText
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

    val copyEmail: (String) -> Unit = { email ->
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("HR email", email))
            viewModel.reportMessage("Copied $email")
        } else {
            viewModel.reportMessage("Couldn't copy the email", isError = true)
        }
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
                isLaw = isLaw,
                onCopyEmail = copyEmail,
                onOpenUrl = onOpenExternalUrl,
                onOpenApply = { openApply(summary) },
                onAskInChat = if (onAskInChat != null) {
                    {
                        val attachment = summary.toChatJobAttachment(state.profileId)
                        if (!embedded) viewModel.closeDetail()
                        onAskInChat(attachment)
                    }
                } else {
                    null
                },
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
        applyNavigationBarPadding = onBack != null,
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
                    contentDescription = if (isLaw) "Poll law sources for new roles" else "Poll ATS for new jobs",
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
            if (state.canSwitchProfiles) {
                Box {
                    PcIconButton(
                        icon = Icons.Rounded.MoreVert,
                        contentDescription = "Jobs options",
                        tint = if (isAdminPeekingOther) colors.accent else colors.textDim,
                        onClick = { overflowExpanded = true },
                    )
                    PcContextDropdownMenu(
                        expanded = overflowExpanded,
                        onDismissRequest = { overflowExpanded = false },
                        headerTitle = "Jobs board",
                        headerSubtitle = if (isLaw) "Viewing Amrita (Law)" else "Viewing Ayush (SWE)",
                    ) {
                        val targetId = if (state.profileId == JobsProfileIds.AMRITA) {
                            JobsProfileIds.AYUSH
                        } else {
                            JobsProfileIds.AMRITA
                        }
                        val toggleLabel = if (targetId == JobsProfileIds.AMRITA) {
                            "View: Amrita (Law)"
                        } else {
                            "Back to Ayush (SWE)"
                        }
                        PcContextMenuItem(
                            label = toggleLabel,
                            icon = Icons.Rounded.SwapHoriz,
                            onClick = {
                                overflowExpanded = false
                                viewModel.selectProfile(targetId)
                            },
                        )
                    }
                }
            }
        },
        headerBottom = {
            Column(modifier = Modifier.fillMaxWidth()) {
                if (isLaw) {
                    LawEligibilityRow(
                        selected = state.selectedEligibility ?: LawEligibility.MY_YEAR,
                        counts = state.stats?.byEligibility.orEmpty(),
                        onSelect = viewModel::setEligibility,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    LawFilterRow(
                        filters = state.filters,
                        onSetSourceType = viewModel::setSourceType,
                        onToggleOpportunityType = viewModel::toggleOpportunityType,
                        onToggleFirmTier = viewModel::toggleFirmTier,
                        onToggleCity = viewModel::toggleLawCity,
                        onToggleSaved = viewModel::toggleSaved,
                        onToggleApplied = viewModel::toggleApplied,
                    )
                } else {
                    JobsFilterRow(
                        filters = state.filters,
                        onToggleCompAligned = viewModel::toggleCompAligned,
                        onToggleRemote = viewModel::toggleRemote,
                        onToggleBengaluru = viewModel::toggleBengaluru,
                        onToggleSaved = viewModel::toggleSaved,
                        onToggleApplied = viewModel::toggleApplied,
                    )
                }
            }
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
                        onOpenApply = openApply,
                        onAskInChat = if (onAskInChat != null) {
                            { job -> onAskInChat(job.toChatJobAttachment(state.profileId)) }
                        } else {
                            null
                        },
                        onRetry = { viewModel.refresh() },
                        onClearFilters = {
                            if (isLaw) {
                                viewModel.clearFilters()
                            } else {
                                if (state.filters.remote) viewModel.toggleRemote()
                                if (state.filters.bengaluru) viewModel.toggleBengaluru()
                                if (state.filters.saved) viewModel.toggleSaved()
                                if (state.filters.applied) viewModel.toggleApplied()
                            }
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
                                        title = if (isLaw) "Select a role" else "Select a job",
                                        body = if (isLaw) {
                                            "Pick a role on the left to see its fit breakdown, stipend, deadline and contact. Use j / k to move."
                                        } else {
                                            "Pick a role on the left to see its fit breakdown, salary and JD. Use j / k to move."
                                        },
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
            // True-black sheet so the #141414 detail cards keep their contrast (matches DeX / list).
            containerColor = colors.bg,
        ) {
            detailContent(false)
        }
    }

    val blockTarget = pendingBlock
    if (blockTarget != null) {
        val domain = blockTarget.companyDomain?.takeIf { it.isNotBlank() } ?: blockTarget.displayCompany
        PcConfirmDialog(
            title = "Block ${blockTarget.displayCompany}?",
            message = if (isLaw) {
                "Every open role at $domain will be skipped and the firm is left out of future polls. Nothing is sent to the firm."
            } else {
                "Every open job at $domain will be skipped and the company is left out of future polls. Nothing is sent to the company."
            },
            confirmLabel = if (isLaw) "Block firm" else "Block company",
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

/**
 * Law year-of-study strip (single select): My Year (4th Yr) · Internships · Assessment / PPO ·
 * Final Yr & Freshers · All, with open-board counts from `/stats` when the server sends them.
 */
@Composable
private fun LawEligibilityRow(
    selected: String,
    counts: Map<String, Int>,
    onSelect: (String) -> Unit,
) {
    val rowState = rememberLazyListState()
    LazyRow(
        state = rowState,
        modifier = Modifier
            .fillMaxWidth()
            .pcHorizontalWheelScroll(rowState),
        contentPadding = PaddingValues(horizontal = PcDimens.ScreenPad - 4.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items(count = LawEligibility.OPTIONS.size, key = { "elig_${LawEligibility.OPTIONS[it].first}" }) { idx ->
            val (value, label) = LawEligibility.OPTIONS[idx]
            PcFilterChip(
                label = label,
                selected = selected == value,
                onClick = { onSelect(value) },
                count = counts[value],
            )
        }
    }
}

/**
 * Year-of-study badge ("4th Yr · 2028 OK", "Final Yr Only (5th Yr)"...): neutral pill, mint text
 * only when she can apply now (accent stays sparing, no fill).
 */
@Composable
private fun EligibilityPill(job: JobSummary) {
    val label = job.eligibilityBadge ?: return
    val colors = PcTheme.colors
    PcPill(
        text = label,
        color = if (job.isEligibleNow) colors.accent else colors.textDim,
        backgroundColor = colors.surfaceRaised,
    )
}

/** Law filters: Source (single) · Opportunity type · Firm tier · City (single) · Status. */
@Composable
private fun LawFilterRow(
    filters: JobsFilters,
    onSetSourceType: (String?) -> Unit,
    onToggleOpportunityType: (String) -> Unit,
    onToggleFirmTier: (String) -> Unit,
    onToggleCity: (String) -> Unit,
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
        verticalAlignment = Alignment.CenterVertically,
    ) {
        item(key = "src_all") {
            PcFilterChip(label = "All", selected = filters.sourceType == null, onClick = { onSetSourceType(null) })
        }
        item(key = "src_live") {
            PcFilterChip(
                label = "Live",
                selected = filters.sourceType == LawSourceType.LIVE_POSTING,
                onClick = { onSetSourceType(LawSourceType.LIVE_POSTING) },
            )
        }
        item(key = "src_portal") {
            PcFilterChip(
                label = "Portals",
                selected = filters.sourceType == LawSourceType.FIRM_PORTAL,
                onClick = { onSetSourceType(LawSourceType.FIRM_PORTAL) },
            )
        }
        item(key = "div_opp") { FilterGroupDivider() }
        items(count = LawOpportunityType.ALL.size, key = { "opp_${LawOpportunityType.ALL[it]}" }) { idx ->
            val value = LawOpportunityType.ALL[idx]
            PcFilterChip(
                label = opportunityTypeLabel(value) ?: value,
                selected = value in filters.opportunityTypes,
                onClick = { onToggleOpportunityType(value) },
            )
        }
        item(key = "div_tier") { FilterGroupDivider() }
        items(count = LawFirmTier.ALL.size, key = { "tier_${LawFirmTier.ALL[it]}" }) { idx ->
            val value = LawFirmTier.ALL[idx]
            PcFilterChip(
                label = firmTierLabelFor(value) ?: value,
                selected = value in filters.firmTiers,
                onClick = { onToggleFirmTier(value) },
            )
        }
        item(key = "div_city") { FilterGroupDivider() }
        items(count = LawCity.ALL.size, key = { "city_${LawCity.ALL[it].first}" }) { idx ->
            val (value, label) = LawCity.ALL[idx]
            PcFilterChip(
                label = label,
                selected = filters.lawCity == value,
                onClick = { onToggleCity(value) },
            )
        }
        item(key = "div_status") { FilterGroupDivider() }
        item(key = "saved") { PcFilterChip(label = "Saved", selected = filters.saved, onClick = onToggleSaved) }
        item(key = "applied") { PcFilterChip(label = "Applied", selected = filters.applied, onClick = onToggleApplied) }
    }
}

@Composable
private fun FilterGroupDivider() {
    val colors = PcTheme.colors
    Box(
        modifier = Modifier
            .padding(horizontal = 6.dp)
            .width(1.dp)
            .height(20.dp)
            .background(colors.hairline),
    )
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
    onOpenApply: (JobSummary) -> Unit,
    onAskInChat: ((JobSummary) -> Unit)?,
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
                    state.unavailable && state.isLaw -> PcEmptyState(
                        icon = Icons.Rounded.Work,
                        title = "${state.activeProfile.displayLabel}'s law engine isn't running yet",
                        body = "It switches on by itself once the law job-search engine is set up on the laptop.",
                        action = { PcButton(label = "Check again", onClick = onRetry, variant = PcButtonVariant.Subtle, compact = true) },
                    )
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
                    val narrowed = state.filters.isNarrowed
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
                            body = if (state.isLaw) {
                                "Poll the law boards and firm portals to look for new roles."
                            } else {
                                "Poll the ATS boards to look for new roles."
                            },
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
                onOpenApply = { onOpenApply(job) },
                onAskInChat = if (onAskInChat != null) ({ onAskInChat(job) }) else null,
                law = state.isLaw,
            )
        }
    }
}

@Composable
private fun JobCard(
    job: JobSummary,
    selected: Boolean,
    onClick: () -> Unit,
    onOpenApply: () -> Unit = {},
    onAskInChat: (() -> Unit)? = null,
    law: Boolean = false,
) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    val shape = RoundedCornerShape(PcDimens.RadiusLg)
    var contextMenuExpanded by remember { mutableStateOf(false) }
    var contextMenuAnchor by remember { mutableStateOf(Offset.Zero) }

    Box {
        PcCard(
            modifier = if (selected) Modifier.border(1.dp, colors.textFaint, shape) else Modifier,
            contentPadding = PaddingValues(14.dp),
            onClick = onClick,
            onLongClick = if (onAskInChat != null) {
                {
                    contextMenuAnchor = Offset.Zero
                    contextMenuExpanded = true
                }
            } else {
                null
            },
            onSecondaryClick = if (onAskInChat != null) {
                { offset ->
                    contextMenuAnchor = offset
                    contextMenuExpanded = true
                }
            } else {
                null
            },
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
        if (law) {
            StipendRow(job = job, prominent = false)
            val hasMeta = job.eligibilityBadge != null || job.opportunityLabel != null ||
                !job.location.isNullOrBlank() || job.deadline != null || job.priorRelation != null
            if (hasMeta) {
                Spacer(modifier = Modifier.height(8.dp))
                LawMetaRow(job = job)
            }
            val practices = job.practices
            if (practices.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = practices.joinToString(" · "),
                    style = type.caption,
                    color = colors.textFaint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else {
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

        if (contextMenuExpanded && onAskInChat != null) {
            PcContextDropdownMenu(
                expanded = true,
                onDismissRequest = { contextMenuExpanded = false },
                anchorOffset = contextMenuAnchor,
                headerTitle = job.displayCompany,
                headerSubtitle = job.displayTitle,
            ) {
                PcContextMenuItem(
                    label = "Ask in Chat",
                    icon = Icons.Rounded.ChatBubble,
                    iconTint = colors.accent,
                    onClick = {
                        contextMenuExpanded = false
                        onAskInChat()
                    },
                )
                if (job.apply != null) {
                    PcContextMenuItem(
                        label = if (law && job.isFirmPortal) "Open portal" else "Open Apply",
                        icon = Icons.Rounded.OpenInNew,
                        onClick = {
                            contextMenuExpanded = false
                            onOpenApply()
                        },
                    )
                }
            }
        }
    }
}

/** Law stipend / A0 line with the firm-tier badge. */
@Composable
private fun StipendRow(job: JobSummary, prominent: Boolean) {
    val colors = PcTheme.colors
    val stipend = job.stipendText
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = stipend ?: "Stipend not listed",
            color = if (stipend == null) colors.textFaint else colors.text,
            style = TabularNumStyle.copy(
                fontSize = if (prominent) 17.sp else 14.5.sp,
                fontWeight = FontWeight.Medium,
            ),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        job.firmTierLabel?.let { FirmTierBadge(label = it) }
    }
}

@Composable
private fun FirmTierBadge(label: String) {
    val colors = PcTheme.colors
    Box(
        modifier = Modifier
            .height(24.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(colors.surfaceRaised)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = colors.text,
            style = TabularNumStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
            maxLines = 1,
        )
    }
}

@Composable
private fun DeadlinePill(raw: String?) {
    val info = remember(raw) { deadlineInfo(raw) } ?: return
    val tone = when (info.urgency) {
        DeadlineUrgency.Passed -> PcTone.Bad
        DeadlineUrgency.Soon -> PcTone.Warn
        DeadlineUrgency.Later -> PcTone.Dim
    }
    PcPill(label = info.label, tone = tone, icon = Icons.Rounded.CalendarToday)
}

/** Eligibility, opportunity type, location, deadline and prior-relationship chips for a law role. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LawMetaRow(job: JobSummary, showStatus: Boolean = false) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    val location = job.location?.takeIf { it.isNotBlank() }
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (showStatus && job.jobStatus != JobStatus.New) JobStatusPill(status = job.jobStatus)
        EligibilityPill(job = job)
        job.opportunityLabel?.let { PcPill(label = it, tone = PcTone.Dim) }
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
        DeadlinePill(raw = job.deadline)
        job.priorRelation?.let { PcPill(label = it, tone = PcTone.Dim, icon = Icons.Rounded.Group) }
    }
}

@Composable
private fun FitScoreBadge(score: Int, large: Boolean = false, small: Boolean = false) {
    val colors = PcTheme.colors
    val (bg, fg) = when (fitScoreBand(score)) {
        0 -> colors.accentSoft to colors.accent
        1 -> colors.surfaceRaised to colors.text
        else -> colors.surfaceRaised to colors.textFaint
    }
    val size = when {
        large -> 52.dp
        small -> 34.dp
        else -> 42.dp
    }
    Box(
        modifier = Modifier
            .size(size)
            .clip(RoundedCornerShape(if (small) PcDimens.RadiusSm else PcDimens.RadiusMd))
            .background(bg),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = score.toString(),
            color = fg,
            style = TabularNumStyle.copy(
                fontSize = when {
                    large -> 20.sp
                    small -> 14.sp
                    else -> 16.sp
                },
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
    isLaw: Boolean = false,
    onCopyEmail: (String) -> Unit = {},
    onOpenUrl: (String) -> Unit = {},
    onOpenApply: () -> Unit,
    onAskInChat: (() -> Unit)? = null,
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
    val topPad = if (embeddedInPane) 8.dp else 4.dp
    val topPadPx = with(LocalDensity.current) { topPad.roundToPx() }
    var headerHeightPx by remember { mutableIntStateOf(0) }
    // Compact header appears once the full header (company, title, meta) has scrolled away.
    val showStickyHeader by remember {
        derivedStateOf { headerHeightPx > 0 && scroll.value > topPadPx + headerHeightPx }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (embeddedInPane) Modifier.fillMaxSize() else Modifier),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (embeddedInPane) Modifier.fillMaxSize() else Modifier)
                .verticalScroll(scroll)
                .padding(horizontal = sidePad)
                .padding(top = topPad, bottom = if (embeddedInPane) 40.dp else 24.dp)
                .then(if (embeddedInPane) Modifier.navigationBarsPadding() else Modifier),
            verticalArrangement = Arrangement.spacedBy(DETAIL_SECTION_GAP),
        ) {
            // Header (title row + meta pills), measured so the sticky header knows when to appear.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .onSizeChanged { headerHeightPx = it.height },
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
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
                if (isLaw) {
                    LawMetaRow(job = summary, showStatus = true)
                } else if (location != null || summary.remoteLabel != null || summary.stretch != null || summary.jobStatus != JobStatus.New) {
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
            }

            // Salary (SWE) or stipend / A0 (law)
            if (isLaw) {
                PcCard(contentPadding = PaddingValues(14.dp)) {
                    Text(text = "Stipend / A0", style = type.label, color = colors.textFaint)
                    Spacer(modifier = Modifier.height(6.dp))
                    StipendRow(job = summary, prominent = true)
                    val months = summary.months
                    val source = summary.sourceLabel
                    val lawFacts = listOfNotNull(
                        months.takeIf { it.isNotEmpty() }?.let { "For ${it.joinToString(", ")}" },
                        source?.let { "via $it" },
                    )
                    if (lawFacts.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(text = lawFacts.joinToString(" · "), style = type.caption, color = colors.textDim)
                    }
                }
            } else {
                PcCard(contentPadding = PaddingValues(14.dp)) {
                    Text(text = "Compensation", style = type.label, color = colors.textFaint)
                    Spacer(modifier = Modifier.height(6.dp))
                    SalaryRow(job = summary, prominent = true)
                    if (summary.meetsCompFloor == false) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(text = "Below the ₹80L TC floor", style = type.caption, color = colors.warn)
                    }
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
                val applyLabel = when {
                    !isLaw -> "Open Apply ↗"
                    summary.isFirmPortal -> "Open portal ↗"
                    else -> "Apply ↗"
                }
                if (onAskInChat != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(PcDimens.Space2),
                    ) {
                        PcButton(
                            label = applyLabel,
                            onClick = onOpenApply,
                            enabled = summary.apply != null,
                            modifier = Modifier.weight(1f),
                        )
                        PcButton(
                            label = "Ask in Chat",
                            onClick = onAskInChat,
                            variant = PcButtonVariant.Subtle,
                            icon = Icons.Rounded.ChatBubble,
                            modifier = Modifier.weight(1f),
                        )
                    }
                } else {
                    PcButton(
                        label = applyLabel,
                        onClick = onOpenApply,
                        enabled = summary.apply != null,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(PcDimens.Space2),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PcButton(
                        label = when {
                            busyAction == JobsBusy.TAILOR -> "Tailoring…"
                            isLaw && latestPdf != null -> "Re-tailor law CV"
                            isLaw -> "Tailor law CV"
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
                        text = if (isLaw) {
                            "Building a tailored law CV. This usually takes a few seconds."
                        } else {
                            "Building a tailored CV. This usually takes a few seconds."
                        },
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
                val email = summary.email
                if (isLaw && email != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(PcDimens.Space2),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        PcButton(
                            label = "Copy HR email",
                            onClick = { onCopyEmail(email) },
                            variant = PcButtonVariant.Subtle,
                            icon = Icons.Rounded.ContentCopy,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = email,
                            style = type.caption,
                            color = colors.textDim,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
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
                        label = if (isLaw) "Block firm" else "Block company",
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

            // Fit breakdown (penalty-only rows such as Scope only when the penalty fired)
            val components = remember(summary.scoreComponents) { visibleScoreComponents(summary.components) }
            if (components.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(PcDimens.Space2)) {
                    PcSectionLabel(label = "Fit breakdown")
                    PcCard(contentPadding = PaddingValues(16.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            components.forEach { c -> ScoreComponentRow(component = c) }
                        }
                    }
                }
            }

            // Fit signals: humanized fit_notes minus what the sheet already shows (skills, comp, pills).
            val signals = remember(summary, isLaw) { fitSignals(summary, isLaw) }
            if (signals.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(PcDimens.Space2)) {
                    PcSectionLabel(label = "Fit signals")
                    PcCard(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
                        signals.forEachIndexed { index, signal ->
                            FitSignalRow(signal = signal, showDivider = index < signals.lastIndex)
                        }
                    }
                }
            }

            val practices = summary.practices
            if (isLaw && practices.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(PcDimens.Space2)) {
                    PcSectionLabel(label = "Practice areas")
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        practices.forEach { area -> PcPill(label = area, tone = PcTone.Dim) }
                    }
                }
            }

            if (summary.skills.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(PcDimens.Space2)) {
                    PcSectionLabel(label = if (isLaw) "Matched strengths" else "Matched skills")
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
                    PcSectionLabel(label = if (isLaw) "Posting" else "Job description")
                    PcCard(contentPadding = PaddingValues(16.dp)) {
                        jdBlocks.forEachIndexed { index, block ->
                            JdBlockText(block = block, previous = jdBlocks.getOrNull(index - 1), onOpenUrl = onOpenUrl)
                        }
                    }
                }
            } else if (detail != null) {
                Text(text = "No job description captured.", style = type.caption, color = colors.textFaint)
            }
        }

        AnimatedVisibility(
            visible = showStickyHeader,
            enter = fadeIn(tween(140)),
            exit = fadeOut(tween(120)),
            modifier = Modifier.align(Alignment.TopCenter),
        ) {
            JobDetailStickyHeader(
                summary = summary,
                horizontalPadding = sidePad,
                showClose = embeddedInPane,
                onClose = onClose,
            )
        }
    }
}

/**
 * Compact header pinned above the scrolling detail column (score · company · role) so scrolled
 * content passes under a crisp edge instead of the sheet drag handle.
 */
@Composable
private fun JobDetailStickyHeader(
    summary: JobSummary,
    horizontalPadding: Dp,
    showClose: Boolean,
    onClose: () -> Unit,
) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.bg),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = horizontalPadding, end = if (showClose) horizontalPadding - 8.dp else horizontalPadding)
                .padding(vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FitScoreBadge(score = summary.score, small = true)
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = summary.displayCompany,
                    style = type.label,
                    color = colors.textDim,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = summary.displayTitle,
                    style = type.cardTitle,
                    color = colors.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (showClose) {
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
        HorizontalDivider(thickness = 0.5.dp, color = colors.hairline)
    }
}

@Composable
private fun FitSignalRow(signal: FitSignal, showDivider: Boolean) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Text(
                text = signal.label,
                style = type.caption,
                color = colors.textFaint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .width(92.dp)
                    .padding(top = 1.dp),
            )
            Text(
                text = signal.value,
                style = type.body.copy(fontSize = 14.sp, lineHeight = 20.sp),
                color = if (signal.tone == FitSignalTone.Warn) colors.warn else colors.text,
                modifier = Modifier.weight(1f),
            )
        }
        if (showDivider) HorizontalDivider(thickness = 0.5.dp, color = colors.hairline)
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
        negative -> 1f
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

/** One JD block inside the description card; spacing depends on the [previous] block. */
@Composable
private fun JdBlockText(block: JdBlock, previous: JdBlock?, onOpenUrl: (String) -> Unit) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    val top = when {
        previous == null -> 0.dp
        block.heading -> 16.dp
        previous.heading -> 6.dp
        block.bullet && previous.bullet -> 6.dp
        else -> 10.dp
    }
    val bodyStyle = type.body.copy(lineHeight = 22.sp)
    val bodyColor = colors.text.copy(alpha = 0.86f)
    if (block.heading) {
        Text(
            text = block.text,
            style = type.body.copy(fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold),
            color = colors.text,
            modifier = Modifier.padding(top = top),
        )
        return
    }
    val currentOpenUrl by rememberUpdatedState(onOpenUrl)
    val linkColor = colors.accent
    val annotated = remember(block.text, linkColor) {
        jdAnnotatedText(text = block.text, linkColor = linkColor, onOpenUrl = { url -> currentOpenUrl(url) })
    }
    if (block.bullet) {
        Row(modifier = Modifier.padding(top = top)) {
            Text(
                text = "•",
                style = bodyStyle,
                color = colors.textFaint,
                modifier = Modifier.width(16.dp),
            )
            Text(text = annotated, style = bodyStyle, color = bodyColor, modifier = Modifier.weight(1f))
        }
    } else {
        Text(text = annotated, style = bodyStyle, color = bodyColor, modifier = Modifier.padding(top = top))
    }
}

/** JD text with inline `http(s)://` URLs as mint links showing a shortened label (see [splitJdLinks]). */
private fun jdAnnotatedText(text: String, linkColor: Color, onOpenUrl: (String) -> Unit): AnnotatedString {
    val runs = splitJdLinks(text)
    return buildAnnotatedString {
        runs.forEach { run ->
            val url = run.url
            if (url == null) {
                append(run.text)
            } else {
                withLink(
                    LinkAnnotation.Url(
                        url = url,
                        styles = TextLinkStyles(
                            style = SpanStyle(color = linkColor),
                            hoveredStyle = SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline),
                            pressedStyle = SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline),
                        ),
                        linkInteractionListener = { onOpenUrl(url) },
                    ),
                ) {
                    append(run.text)
                }
            }
        }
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
