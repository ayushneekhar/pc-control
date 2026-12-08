package com.neekhar.pccontrol.feature.root

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.CheckBox
import androidx.compose.material.icons.rounded.CheckBoxOutlineBlank
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.MonoTextStyle
import com.neekhar.pccontrol.core.theme.PcDimens
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.PcBannerVisibility
import com.neekhar.pccontrol.core.ui.PcBottomSheet
import com.neekhar.pccontrol.core.ui.PcButton
import com.neekhar.pccontrol.core.ui.PcButtonVariant
import com.neekhar.pccontrol.core.ui.PcCard
import com.neekhar.pccontrol.core.ui.PcConfirmDialog
import com.neekhar.pccontrol.core.ui.PcContentCrossfade
import com.neekhar.pccontrol.core.ui.PcErrorBanner
import com.neekhar.pccontrol.core.ui.PcListCard
import com.neekhar.pccontrol.core.ui.PcMotion
import com.neekhar.pccontrol.core.ui.PcPill
import com.neekhar.pccontrol.core.ui.PcScaffold
import com.neekhar.pccontrol.core.ui.PcSectionLabel
import com.neekhar.pccontrol.core.ui.RollingNumberText
import com.neekhar.pccontrol.core.ui.pcPressScale
import com.neekhar.pccontrol.core.ui.rememberAdaptiveHorizontalPadding
import com.neekhar.pccontrol.core.ui.rememberReducedMotion
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RootScreen(
    viewModel: RootViewModel,
    initialRequestId: String? = null,
    onOpenSettings: () -> Unit = {},
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val pullState = rememberPullToRefreshState()

    LifecycleResumeEffect(viewModel) {
        viewModel.setScreenVisible(true)
        onPauseOrDispose {
            viewModel.setScreenVisible(false)
        }
    }

    LaunchedEffect(initialRequestId) {
        if (!initialRequestId.isNullOrBlank()) {
            viewModel.openDetail(initialRequestId)
        }
    }

    val statusDotColor = when (state.rootdState) {
        RootdState.DOWN -> colors.bad
        RootdState.NOT_INSTALLED -> colors.warn
        else -> null
    }
    val statusLabel = when (state.rootdState) {
        RootdState.NOT_INSTALLED -> "rootd not installed"
        RootdState.DOWN -> "rootd not running"
        else -> null
    }

    val listState = rememberLazyListState()
    val reducedMotion = rememberReducedMotion()
    val visiblePending = state.visiblePending
    val waitingLoading = state.rootdState == RootdState.UNKNOWN && !state.isLive && visiblePending.isEmpty()

    PcScaffold(
        title = "Root",
        statusText = statusLabel,
        statusColor = statusDotColor,
        listState = listState,
        applyNavigationBarPadding = false,
    ) { innerPadding ->
        val topPad = innerPadding.calculateTopPadding()
        val extraSidePad = (rememberAdaptiveHorizontalPadding(maxWidth = 840.dp) - PcDimens.ScreenPad).coerceAtLeast(0.dp)
        PullToRefreshBox(
            isRefreshing = state.isRefreshing,
            onRefresh = viewModel::refresh,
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
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = extraSidePad,
                    end = extraSidePad,
                    top = topPad,
                    bottom = PcDimens.Space8,
                ),
                verticalArrangement = Arrangement.spacedBy(PcDimens.Space2),
            ) {
                item(key = "banner_not_installed") {
                    PcBannerVisibility(
                        visible = state.rootdState == RootdState.NOT_INSTALLED,
                        label = "rootBannerNotInstalled",
                    ) {
                        PcCard(
                            modifier = Modifier.padding(
                                start = PcDimens.ScreenPad,
                                end = PcDimens.ScreenPad,
                                bottom = PcDimens.Space4,
                            ),
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = "rootd isn't installed yet",
                                    color = colors.text,
                                    style = type.cardTitle.copy(fontWeight = FontWeight.SemiBold),
                                )
                                Text(
                                    text = "Root approvals need the root daemon on the laptop. Run this once in a terminal:",
                                    color = colors.textDim,
                                    style = type.body,
                                )
                                Text(
                                    text = "sudo ~/code/pc-control/server/install-rootd.sh",
                                    color = colors.accent,
                                    style = MonoTextStyle.copy(
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = type.caption.fontSize,
                                        lineHeight = type.caption.lineHeight,
                                    ),
                                )
                            }
                        }
                    }
                }

                item(key = "banner_down") {
                    PcBannerVisibility(
                        visible = state.rootdState == RootdState.DOWN,
                        label = "rootBannerDown",
                    ) {
                        PcErrorBanner(
                            message = "rootd is not running · Check: sudo systemctl status rootd",
                            modifier = Modifier.padding(
                                start = PcDimens.ScreenPad,
                                end = PcDimens.ScreenPad,
                                bottom = PcDimens.Space4,
                            ),
                        )
                    }
                }

                item(key = "banner_enroll") {
                    PcBannerVisibility(
                        visible = state.rootdState == RootdState.OK && !state.enrolled,
                        label = "rootBannerEnroll",
                    ) {
                        PcCard(
                            modifier = Modifier.padding(
                                start = PcDimens.ScreenPad,
                                end = PcDimens.ScreenPad,
                                bottom = PcDimens.Space4,
                            ),
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Fingerprint,
                                        contentDescription = null,
                                        tint = colors.warn,
                                        modifier = Modifier.size(20.dp),
                                    )
                                    Text(
                                        text = "This phone can't approve yet",
                                        color = colors.text,
                                        style = type.cardTitle.copy(fontWeight = FontWeight.SemiBold),
                                    )
                                }
                                Text(
                                    text = "Set up root approvals in Settings to enroll this phone's hardware key.",
                                    color = colors.textDim,
                                    style = type.body,
                                )
                                PcButton(
                                    label = "Open Settings",
                                    variant = PcButtonVariant.Subtle,
                                    onClick = onOpenSettings,
                                )
                            }
                        }
                    }
                }

                item(key = "sec_waiting") {
                    PcSectionLabel(
                        label = "Waiting for you",
                        modifier = Modifier.padding(horizontal = PcDimens.ScreenPad),
                    )
                }

                if (visiblePending.isEmpty()) {
                    item(key = "empty_waiting") {
                        PcContentCrossfade(
                            targetState = waitingLoading,
                            durationMillis = PcMotion.CrossfadeSkeleton,
                            label = "rootWaitingCrossfade",
                            modifier = Modifier
                                .animateItem(
                                    fadeInSpec = PcMotion.fadeSpec(PcMotion.CrossfadeSkeleton, reducedMotion),
                                    placementSpec = PcMotion.gentleSpec(reducedMotion),
                                    fadeOutSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                                )
                                .padding(horizontal = PcDimens.ScreenPad),
                        ) { loading ->
                            if (loading) {
                                RootWaitingSkeletonCard()
                            } else {
                                CompactRootEmptyCard()
                            }
                        }
                    }
                } else {
                    items(
                        count = visiblePending.size,
                        key = { "pending_${visiblePending[it].id}" },
                    ) { idx ->
                        val req = visiblePending[idx]
                        PendingRequestCard(
                            req = req,
                            busyKey = state.busyKey,
                            onDecide = { d -> viewModel.decide(req, d) },
                            onOpenDetail = { viewModel.openDetail(req.id) },
                            modifier = Modifier
                                .animateItem(
                                    fadeInSpec = PcMotion.fadeSpec(PcMotion.FadeStandard, reducedMotion),
                                    placementSpec = PcMotion.gentleSpec(reducedMotion),
                                    fadeOutSpec = PcMotion.fadeSpec(PcMotion.FadeStandard, reducedMotion),
                                )
                                .padding(
                                    start = PcDimens.ScreenPad,
                                    end = PcDimens.ScreenPad,
                                    top = if (idx > 0) 4.dp else 0.dp,
                                ),
                        )
                    }
                }

                item(key = "sec_history") {
                    PcSectionLabel(
                        label = "History",
                        modifier = Modifier.padding(
                            start = PcDimens.ScreenPad,
                            end = PcDimens.ScreenPad,
                            top = PcDimens.Space4,
                        ),
                    )
                }

                item(key = "history_err") {
                    var lastHistErr by remember { mutableStateOf(state.historyError) }
                    if (state.historyError != null) lastHistErr = state.historyError
                    PcBannerVisibility(
                        visible = state.historyError != null,
                        label = "rootHistoryErrBanner",
                    ) {
                        lastHistErr?.let { err ->
                            PcErrorBanner(
                                message = err,
                                modifier = Modifier.padding(horizontal = PcDimens.ScreenPad),
                            )
                        }
                    }
                }

                if (state.history.isEmpty() && state.historyError == null) {
                    item(key = "history_empty") {
                        Text(
                            text = "No commands yet.",
                            color = colors.textFaint,
                            style = type.caption,
                            modifier = Modifier.padding(horizontal = PcDimens.ScreenPad + 4.dp),
                        )
                    }
                } else if (state.history.isNotEmpty()) {
                    item(key = "history_list") {
                        PcListCard(modifier = Modifier.padding(horizontal = PcDimens.ScreenPad)) {
                            state.history.forEachIndexed { idx, item ->
                                if (idx > 0) {
                                    HorizontalDivider(color = colors.hairline, thickness = 0.5.dp)
                                }
                                HistoryRow(
                                    req = item,
                                    onClick = { viewModel.openDetail(item.id) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (state.selectedId != null) {
        PcBottomSheet(
            onDismissRequest = viewModel::closeDetail,
            contentPadding = PaddingValues(0.dp),
        ) {
            RootDetailSheetContent(
                req = state.detailRequest,
                loading = state.detailLoading,
                error = state.detailError,
                busyKey = state.busyKey,
                onDecide = { r, d -> viewModel.decide(r, d) },
                onClose = viewModel::closeDetail,
            )
        }
    }

    val alert = state.alert
    if (alert != null) {
        PcConfirmDialog(
            title = alert.title,
            message = alert.message,
            confirmLabel = if (alert.requiresReenroll) "Open Settings" else "OK",
            dismissLabel = if (alert.requiresReenroll) "Close" else null,
            onConfirm = {
                viewModel.dismissAlert()
                if (alert.requiresReenroll) onOpenSettings()
            },
            onDismiss = viewModel::dismissAlert,
        )
    }
}

@Composable
private fun RootWaitingSkeletonCard(modifier: Modifier = Modifier) {
    val colors = LocalPcColors.current
    PcCard(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = PcDimens.Space4, vertical = 18.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .width(148.dp)
                    .height(16.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(colors.surfaceRaised),
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth(0.78f)
                    .height(13.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(colors.surfaceRaised),
            )
        }
    }
}

/**
 * Compact (~120.dp) empty state card for the "Waiting for you" section.
 */
@Composable
private fun CompactRootEmptyCard(modifier: Modifier = Modifier) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    PcCard(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = PcDimens.Space4, vertical = 18.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .background(colors.surfaceRaised),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.VerifiedUser,
                    contentDescription = null,
                    tint = colors.textFaint,
                    modifier = Modifier.size(19.dp),
                )
            }
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "Nothing waiting",
                color = colors.text,
                style = type.cardTitle,
                textAlign = TextAlign.Center,
            )
            Text(
                text = "New root approval requests will appear here.",
                color = colors.textDim,
                style = type.caption,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun PendingRequestCard(
    req: RootRequest,
    busyKey: String?,
    onDecide: (Decision) -> Unit,
    onOpenDetail: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val reducedMotion = rememberReducedMotion()
    val isPending = req.status == "pending"
    val isApprovedOutcome = req.status == "running" || (req.status == "done" && (req.exit == null || req.exit == 0))
    val isDeniedOutcome = req.status == "denied" || (req.status == "done" && req.exit != null && req.exit != 0)
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    LaunchedEffect(req.id, isPending) {
        while (isPending) {
            nowMs = System.currentTimeMillis()
            delay(1_000L)
        }
    }

    val secsLeft = max(0, ((req.expires * 1000.0 - nowMs) / 1000.0).roundToInt())
    val cmd = remember(req.argv) { RootPayload.commandLine(req.argv) }
    val longCmd = remember(req.argv) { RootPayload.isLongCommand(req.argv) }
    var showArgs by remember(req.id, longCmd) { mutableStateOf(longCmd) }
    var reviewedFull by remember(req.id) { mutableStateOf(false) }

    // Subtle breathing accent border while pending; morphs to crisp mint (Approved) or red (Denied)
    val shouldBreatheBorder = isPending && !reducedMotion
    val borderBreathAlpha = if (shouldBreatheBorder) {
        val transition = rememberInfiniteTransition(label = "rootPendingBorder")
        transition.animateFloat(
            initialValue = 0.26f,
            targetValue = 0.78f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = PcMotion.BorderBreathDuration, easing = PcMotion.EaseStandard),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "rootPendingBorderAlpha",
        ).value
    } else {
        0.55f
    }
    val targetBorderColor = when {
        isPending -> colors.accent.copy(alpha = borderBreathAlpha)
        isApprovedOutcome -> colors.ok.copy(alpha = 0.72f)
        isDeniedOutcome -> colors.bad.copy(alpha = 0.72f)
        else -> Color.Transparent
    }
    val cardBorderColor by animateColorAsState(
        targetValue = targetBorderColor,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeStandard, reducedMotion),
        label = "rootCardBorderColor",
    )
    val cardShape = RoundedCornerShape(PcDimens.RadiusLg)

    PcCard(
        modifier = modifier
            .fillMaxWidth()
            .border(width = 1.dp, color = cardBorderColor, shape = cardShape)
            .animateContentSize(animationSpec = PcMotion.gentleSpec(reducedMotion)),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val headerPhase = when {
                    isPending -> 0
                    isApprovedOutcome -> 1
                    isDeniedOutcome -> 2
                    else -> 3
                }
                AnimatedContent(
                    targetState = headerPhase,
                    transitionSpec = {
                        if (reducedMotion) {
                            ContentTransform(fadeIn(tween(0)), fadeOut(tween(0)))
                        } else {
                            ContentTransform(
                                targetContentEnter = fadeIn(tween(PcMotion.FadeFast, easing = PcMotion.EaseOut)) +
                                    scaleIn(initialScale = 0.86f, animationSpec = PcMotion.SpringSnappy),
                                initialContentExit = fadeOut(tween(110, easing = PcMotion.EaseIn)) +
                                    scaleOut(targetScale = 0.86f, animationSpec = PcMotion.SpringSnappy),
                                sizeTransform = SizeTransform(clip = false),
                            )
                        }
                    },
                    label = "rootCardIconMorph",
                ) { phase ->
                    val (icon, tint) = when (phase) {
                        0 -> Icons.Rounded.Security to colors.accent
                        1 -> Icons.Rounded.CheckCircle to colors.ok
                        2 -> Icons.Rounded.Cancel to colors.bad
                        else -> Icons.Rounded.Security to colors.textDim
                    }
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = tint,
                        modifier = Modifier.size(20.dp),
                    )
                }
                Text(
                    text = req.reason.ifBlank { "Root command" },
                    color = colors.text,
                    style = type.cardTitle.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                AnimatedContent(
                    targetState = isPending,
                    transitionSpec = {
                        if (reducedMotion) {
                            ContentTransform(fadeIn(tween(0)), fadeOut(tween(0)))
                        } else {
                            ContentTransform(
                                targetContentEnter = fadeIn(tween(PcMotion.FadeFast, easing = PcMotion.EaseOut)) +
                                    scaleIn(initialScale = 0.90f, animationSpec = PcMotion.SpringSnappy),
                                initialContentExit = fadeOut(tween(110, easing = PcMotion.EaseIn)) +
                                    scaleOut(targetScale = 0.90f, animationSpec = PcMotion.SpringSnappy),
                                sizeTransform = SizeTransform(clip = false),
                            )
                        }
                    },
                    label = "rootCardBadgeMorph",
                ) { pendingNow ->
                    if (pendingNow) {
                        val timerText = "${secsLeft / 60}:${(secsLeft % 60).toString().padStart(2, '0')}"
                        val timerFg by animateColorAsState(
                            targetValue = if (secsLeft < 30) colors.bad else colors.warn,
                            animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                            label = "rootTimerFg",
                        )
                        val timerBg by animateColorAsState(
                            targetValue = if (secsLeft < 30) colors.badSoft else colors.warnSoft,
                            animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                            label = "rootTimerBg",
                        )
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(timerBg)
                                .padding(horizontal = 9.dp, vertical = 4.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            RollingNumberText(
                                text = timerText,
                                color = timerFg,
                                style = type.label.tabular().copy(fontWeight = FontWeight.Medium),
                                label = "rootTimerRoll",
                            )
                        }
                    } else {
                        RootStatusPill(req)
                    }
                }
            }

            if (longCmd) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.warnSoft)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    Text(
                        text = "Long command (${cmd.length} chars) · Review every argument below before approving.",
                        color = colors.warn,
                        style = type.caption,
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.surfaceRaised)
                    .clickable(enabled = !longCmd) { showArgs = !showArgs }
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "# $cmd",
                    color = colors.text,
                    style = MonoTextStyle.copy(
                        fontFamily = FontFamily.Monospace,
                        fontSize = type.body.fontSize,
                        lineHeight = type.body.lineHeight,
                    ),
                )
                if (!longCmd) {
                    Text(
                        text = "${if (showArgs) "Hide" else "Show"} ${req.argv.size} argument${if (req.argv.size == 1) "" else "s"} exactly",
                        color = colors.accent,
                        style = type.caption.copy(fontWeight = FontWeight.Medium),
                    )
                }
            }

            if (showArgs || longCmd) {
                ArgvList(argv = req.argv)
            }

            if (isPending && longCmd) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.surfaceRaised)
                        .border(
                            width = 1.dp,
                            color = if (reviewedFull) colors.ok else colors.warn,
                            shape = RoundedCornerShape(12.dp),
                        )
                        .clickable { reviewedFull = !reviewedFull }
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = if (reviewedFull) Icons.Rounded.CheckBox else Icons.Rounded.CheckBoxOutlineBlank,
                        contentDescription = null,
                        tint = if (reviewedFull) colors.ok else colors.warn,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = "I reviewed all ${req.argv.size} arguments (${cmd.length} chars)",
                        color = colors.text,
                        style = type.body,
                    )
                }
            }

            Text(
                text = "${formatClock(req.created)} · uid ${req.uid} · timeout ${formatDuration(req.timeout)} · id ${req.id.take(8)}",
                color = colors.textFaint,
                style = type.caption.tabular(),
            )

            val actionPhase = when {
                isPending -> 0
                isDeniedOutcome -> 1
                else -> 2
            }
            AnimatedContent(
                targetState = actionPhase,
                transitionSpec = {
                    if (reducedMotion) {
                        ContentTransform(fadeIn(tween(0)), fadeOut(tween(0)))
                    } else {
                        ContentTransform(
                            targetContentEnter = fadeIn(tween(PcMotion.FadeStandard, easing = PcMotion.EaseOut)) +
                                scaleIn(initialScale = 0.96f, animationSpec = PcMotion.SpringSnappy),
                            initialContentExit = fadeOut(tween(120, easing = PcMotion.EaseIn)),
                            sizeTransform = SizeTransform(clip = false),
                        )
                    }
                },
                label = "rootCardFooterMorph",
            ) { phase ->
                when (phase) {
                    0 -> Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        RootActionButton(
                            label = "Deny",
                            variant = PcButtonVariant.Subtle,
                            enabled = busyKey == null,
                            busy = busyKey == "${req.id}:deny",
                            onClick = { onDecide(Decision.DENY) },
                            modifier = Modifier.weight(1f),
                        )
                        RootActionButton(
                            label = "Approve",
                            variant = PcButtonVariant.Primary,
                            enabled = busyKey == null && secsLeft > 0 && (!longCmd || reviewedFull),
                            busy = busyKey == "${req.id}:approve",
                            onClick = { onDecide(Decision.APPROVE) },
                            modifier = Modifier.weight(1.4f),
                        )
                    }
                    1 -> Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp)
                            .clip(RoundedCornerShape(PcDimens.RadiusSm))
                            .background(colors.badSoft)
                            .padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Cancel,
                            contentDescription = null,
                            tint = colors.bad,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = if (req.status == "denied") "Denied" else "Command failed",
                            color = colors.bad,
                            style = type.cardTitle.copy(fontWeight = FontWeight.SemiBold),
                        )
                    }
                    else -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(40.dp)
                                .clip(RoundedCornerShape(PcDimens.RadiusSm))
                                .background(colors.okSoft)
                                .padding(horizontal = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.CheckCircle,
                                contentDescription = null,
                                tint = colors.ok,
                                modifier = Modifier.size(17.dp),
                            )
                            Text(
                                text = if (req.status == "running") "Approved · Running" else "Approved",
                                color = colors.ok,
                                style = type.body.copy(fontWeight = FontWeight.SemiBold),
                            )
                        }
                        PcButton(
                            label = "View output",
                            variant = PcButtonVariant.Subtle,
                            compact = true,
                            onClick = onOpenDetail,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}

/**
 * Root approval action button whose disabled state uses clean `surfaceRaised` + `textFaint`
 * instead of alpha-fading the primary accent fill.
 */
@Composable
private fun RootActionButton(
    label: String,
    variant: PcButtonVariant,
    enabled: Boolean,
    busy: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val interactive = enabled && !busy
    val (bg, fg) = when {
        !enabled && !busy -> colors.surfaceRaised to colors.textFaint
        variant == PcButtonVariant.Primary -> colors.accent to colors.onAccent
        variant == PcButtonVariant.Danger -> colors.badSoft to colors.bad
        else -> colors.surfaceRaised to colors.text
    }
    val interactionSource = remember { MutableInteractionSource() }

    Row(
        modifier = modifier
            .height(44.dp)
            .pcPressScale(
                interactionSource = interactionSource,
                pressedScale = 0.97f,
                enabled = interactive,
            )
            .clip(RoundedCornerShape(PcDimens.RadiusSm))
            .background(bg)
            .clickable(
                enabled = interactive,
                role = Role.Button,
                interactionSource = interactionSource,
                indication = ripple(),
                onClick = onClick,
            )
            .padding(horizontal = PcDimens.Space4),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        if (busy) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.dp,
                color = fg,
            )
        }
        Text(
            text = label,
            color = fg,
            style = type.cardTitle.copy(fontWeight = FontWeight.SemiBold),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ArgvList(argv: List<String>) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(colors.surfaceRaised)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        argv.forEachIndexed { idx, arg ->
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Text(
                    text = idx.toString(),
                    color = colors.textFaint,
                    style = MonoTextStyle.copy(
                        fontFamily = FontFamily.Monospace,
                        fontSize = type.caption.fontSize,
                        lineHeight = type.caption.lineHeight,
                    ),
                    modifier = Modifier.width(20.dp),
                )
                Text(
                    text = if (arg.isEmpty()) "(empty)" else RootPayload.showArg(arg),
                    color = if (arg.isEmpty()) colors.textFaint else colors.text,
                    style = MonoTextStyle.copy(
                        fontFamily = FontFamily.Monospace,
                        fontSize = type.caption.fontSize,
                        lineHeight = type.caption.lineHeight,
                    ),
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun HistoryRow(
    req: RootRequest,
    onClick: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val cmd = remember(req.argv) { RootPayload.commandLine(req.argv).take(120) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = cmd,
                color = colors.text,
                style = MonoTextStyle.copy(
                    fontFamily = FontFamily.Monospace,
                    fontSize = type.caption.fontSize,
                    lineHeight = type.caption.lineHeight,
                    fontWeight = FontWeight.Medium,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val meta = buildString {
                append(formatClock(req.finished ?: req.created))
                if (req.reason.isNotBlank()) {
                    append(" · ")
                    append(req.reason)
                }
            }
            Text(
                text = meta,
                color = colors.textFaint,
                style = type.caption.tabular(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        RootStatusPill(req)
    }
}

@Composable
private fun RootStatusPill(req: RootRequest) {
    val colors = LocalPcColors.current
    val (label, fg, bg) = when {
        req.status == "done" && req.exit != 0 -> Triple(
            if (req.timedOut == true) "Timed out" else "Exit ${req.exit ?: "?"}",
            colors.bad,
            colors.badSoft,
        )
        req.status == "done" -> Triple("Exit 0", colors.ok, colors.okSoft)
        req.status == "pending" -> Triple("Waiting", colors.warn, colors.warnSoft)
        req.status == "running" -> Triple("Running", colors.accent, colors.accentSoft)
        req.status == "denied" -> Triple("Denied", colors.bad, colors.badSoft)
        req.status == "expired" -> Triple("Expired", colors.textFaint, colors.surfaceRaised)
        req.status == "cancelled" -> Triple("Cancelled", colors.textFaint, colors.surfaceRaised)
        else -> Triple("Lost", colors.bad, colors.badSoft)
    }
    PcPill(text = label, color = fg, backgroundColor = bg)
}

@Composable
private fun RootDetailSheetContent(
    req: RootRequest?,
    loading: Boolean,
    error: String?,
    busyKey: String?,
    onDecide: (RootRequest, Decision) -> Unit,
    onClose: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    var reviewedFull by remember(req?.id) { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PcContentCrossfade(
            targetState = loading && req == null,
            durationMillis = PcMotion.CrossfadeSkeleton,
            label = "rootDetailLoadingCrossfade",
        ) { isLoading ->
            if (isLoading) {
                Text(text = "Loading…", color = colors.textDim, style = type.body)
            } else if (error != null && req == null) {
                PcErrorBanner(message = error)
            } else if (req != null) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val cmd = remember(req.argv) { RootPayload.commandLine(req.argv) }
                    val longCmd = remember(req.argv) { RootPayload.isLongCommand(req.argv) }
                    val cmdLen = cmd.length

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = req.reason.ifBlank { "Root command" },
                            color = colors.text,
                            style = type.collapsedTitle,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        RootStatusPill(req)
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.surfaceRaised)
                            .padding(12.dp),
                    ) {
                        Text(
                            text = "# $cmd",
                            color = colors.text,
                            style = MonoTextStyle.copy(
                                fontFamily = FontFamily.Monospace,
                                fontSize = type.caption.fontSize,
                                lineHeight = type.caption.lineHeight,
                            ),
                        )
                    }

                    ArgvList(argv = req.argv)

                    if (req.status == "pending" && longCmd) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(colors.surfaceRaised)
                                .border(
                                    width = 1.dp,
                                    color = if (reviewedFull) colors.ok else colors.warn,
                                    shape = RoundedCornerShape(12.dp),
                                )
                                .clickable { reviewedFull = !reviewedFull }
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                imageVector = if (reviewedFull) Icons.Rounded.CheckBox else Icons.Rounded.CheckBoxOutlineBlank,
                                contentDescription = null,
                                tint = if (reviewedFull) colors.ok else colors.warn,
                                modifier = Modifier.size(20.dp),
                            )
                            Text(
                                text = "I reviewed all ${req.argv.size} arguments ($cmdLen chars)",
                                color = colors.text,
                                style = type.body,
                            )
                        }
                    }

                    if (req.status == "pending") {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            RootActionButton(
                                label = "Deny",
                                variant = PcButtonVariant.Subtle,
                                enabled = busyKey == null,
                                busy = busyKey == "${req.id}:deny",
                                onClick = { onDecide(req, Decision.DENY) },
                                modifier = Modifier.weight(1f),
                            )
                            RootActionButton(
                                label = "Approve",
                                variant = PcButtonVariant.Primary,
                                enabled = busyKey == null && (!longCmd || reviewedFull),
                                busy = busyKey == "${req.id}:approve",
                                onClick = { onDecide(req, Decision.APPROVE) },
                                modifier = Modifier.weight(1.4f),
                            )
                        }
                    }

                    PcCard {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            DetailKvRow("Requested", formatClock(req.created))
                            if (req.decided != null) {
                                val label = if (req.status == "denied") "Denied" else "Approved"
                                val dev = req.device?.let { " · $it" } ?: ""
                                DetailKvRow(label, "${formatClock(req.decided)}$dev")
                            }
                            if (req.finished != null && req.started != null) {
                                DetailKvRow("Ran for", formatDuration((req.finished - req.started).roundToInt().coerceAtLeast(1)))
                            }
                            if (req.exit != null) {
                                DetailKvRow("Exit code", req.exit.toString(), mono = true)
                            }
                            if (!req.snapSha256.isNullOrBlank()) {
                                DetailKvRow("Snapshot SHA-256", req.snapSha256, mono = true)
                            }
                            DetailKvRow("Request ID", req.id, mono = true)
                        }
                    }

                    if (!req.stdout.isNullOrEmpty()) {
                        OutputBlock(title = "Stdout", text = req.stdout, isError = false)
                    }
                    if (!req.stderr.isNullOrEmpty()) {
                        OutputBlock(title = "Stderr", text = req.stderr, isError = true)
                    }
                    if (req.status == "done" && req.stdout.isNullOrEmpty() && req.stderr.isNullOrEmpty()) {
                        Text(
                            text = if (req.outputExpired == true) "Output expired (kept for 24 h)." else "No output.",
                            color = colors.textFaint,
                            style = type.caption,
                        )
                    }
                }
            }
        }

        PcButton(
            label = "Close",
            variant = PcButtonVariant.Subtle,
            onClick = onClose,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(16.dp))
    }
}

@Composable
private fun DetailKvRow(label: String, value: String, mono: Boolean = false) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            color = colors.textDim,
            style = type.caption,
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = value,
            color = colors.text,
            style = if (mono) {
                MonoTextStyle.copy(
                    fontFamily = FontFamily.Monospace,
                    fontSize = type.caption.fontSize,
                    lineHeight = type.caption.lineHeight,
                    fontWeight = FontWeight.Medium,
                )
            } else {
                type.caption.tabular().copy(fontWeight = FontWeight.Medium)
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun OutputBlock(title: String, text: String, isError: Boolean) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val trimmed = remember(text) {
        if (text.length > 60_000) text.take(30_000) + "\n…\n" + text.takeLast(30_000) else text
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = title,
            color = if (isError) colors.bad else colors.textDim,
            style = type.sectionLabel,
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 300.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(colors.surfaceRaised)
                .horizontalScroll(rememberScrollState())
                .padding(12.dp),
        ) {
            Text(
                text = trimmed,
                color = colors.text,
                style = MonoTextStyle.copy(
                    fontFamily = FontFamily.Monospace,
                    fontSize = type.caption.fontSize,
                    lineHeight = type.caption.lineHeight,
                ),
            )
        }
    }
}

private fun formatClock(epochSeconds: Double): String {
    val ms = (epochSeconds * 1000.0).toLong()
    val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    return fmt.format(Date(ms))
}

private fun formatDuration(seconds: Int): String {
    if (seconds < 60) return "${seconds}s"
    val mins = seconds / 60
    val rem = seconds % 60
    return if (rem == 0) "${mins}m" else "${mins}m ${rem}s"
}
