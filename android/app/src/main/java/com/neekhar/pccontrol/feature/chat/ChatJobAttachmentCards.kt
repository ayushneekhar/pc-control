package com.neekhar.pccontrol.feature.chat

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Work
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.neekhar.pccontrol.core.network.ApiResult
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.PcDimens
import com.neekhar.pccontrol.core.theme.TabularNumStyle
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.PcBottomSheet
import com.neekhar.pccontrol.core.ui.PcButton
import com.neekhar.pccontrol.core.ui.PcButtonVariant
import com.neekhar.pccontrol.core.ui.PcFilterChip
import com.neekhar.pccontrol.core.ui.pcHorizontalWheelScroll
import com.neekhar.pccontrol.core.ui.pcHoverHighlight
import com.neekhar.pccontrol.core.ui.pcPointerHand
import com.neekhar.pccontrol.feature.jobs.JobStatus
import com.neekhar.pccontrol.feature.jobs.JobSummary
import com.neekhar.pccontrol.feature.jobs.JobsProfileIds
import com.neekhar.pccontrol.feature.jobs.JobsRepository
import com.neekhar.pccontrol.feature.jobs.fitScoreBand
import com.neekhar.pccontrol.feature.jobs.toChatJobAttachment
import kotlinx.coroutines.delay

/**
 * Compact OLED-native score badge (or Work icon when score is unavailable), matching JobsScreen tokens.
 */
@Composable
private fun JobAttachmentScoreBadge(
    score: Int?,
    size: Dp = 34.dp,
) {
    val colors = LocalPcColors.current
    val (bg, fg) = if (score != null) {
        when (fitScoreBand(score)) {
            0 -> colors.accentSoft to colors.accent
            1 -> colors.surfaceRaised to colors.text
            else -> colors.surfaceRaised to colors.textFaint
        }
    } else {
        colors.surfaceRaised to colors.textDim
    }
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(size)
            .clip(RoundedCornerShape(9.dp))
            .background(bg),
    ) {
        if (score != null) {
            Text(
                text = score.toString(),
                color = fg,
                style = TabularNumStyle.copy(
                    fontSize = if (size >= 34.dp) 13.5.sp else 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                maxLines = 1,
            )
        } else {
            Icon(
                imageVector = Icons.Rounded.Work,
                contentDescription = null,
                tint = fg,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

private fun formatJobHeaderMeta(job: ChatJobAttachment): String {
    val statusObj = job.status.trim().takeIf { it.isNotEmpty() }?.let { JobStatus.fromWire(it) }
    val statusText = statusObj?.takeIf { it != JobStatus.New }?.label
    val profileTag = if (job.normalizedProfile != JobsProfileIds.DEFAULT) {
        job.normalizedProfile.replaceFirstChar { it.uppercase() }
    } else {
        null
    }
    return listOfNotNull(
        job.displayCompany,
        statusText,
        profileTag,
    ).joinToString(" · ")
}

/**
 * Dismissible pending job card strip rendered cleanly above the Chat composer.
 * Single job uses full available composer width; multiple jobs scroll horizontally.
 */
@Composable
fun PendingJobAttachmentsTray(
    jobs: List<ChatJobAttachment>,
    onRemoveJob: (profile: String, jobId: Long) -> Unit,
    onOpenJob: ((ChatJobAttachment) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    if (jobs.isEmpty()) return
    if (jobs.size == 1) {
        PendingJobAttachmentChip(
            job = jobs[0],
            fullWidth = true,
            onClick = if (onOpenJob != null) ({ onOpenJob(jobs[0]) }) else null,
            onRemove = { onRemoveJob(jobs[0].normalizedProfile, jobs[0].jobId) },
            modifier = modifier.fillMaxWidth(),
        )
    } else {
        val scrollState = rememberScrollState()
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = modifier
                .fillMaxWidth()
                .pcHorizontalWheelScroll(scrollState)
                .horizontalScroll(scrollState),
        ) {
            for (job in jobs) {
                PendingJobAttachmentChip(
                    job = job,
                    fullWidth = false,
                    onClick = if (onOpenJob != null) ({ onOpenJob(job) }) else null,
                    onRemove = { onRemoveJob(job.normalizedProfile, job.jobId) },
                )
            }
        }
    }
}

@Composable
private fun PendingJobAttachmentChip(
    job: ChatJobAttachment,
    fullWidth: Boolean,
    onClick: (() -> Unit)?,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val shape = RoundedCornerShape(14.dp)
    val headerMeta = remember(job.company, job.status, job.profile) { formatJobHeaderMeta(job) }
    val metaLine = remember(job.salary, job.location, job.remoteType) { job.metaLine }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier = modifier
            .then(if (fullWidth) Modifier.fillMaxWidth() else Modifier.widthIn(min = 230.dp, max = 280.dp))
            .clip(shape)
            .background(colors.surface)
            .border(0.75.dp, colors.hairline, shape)
            .then(
                if (onClick != null) {
                    Modifier
                        .pcPointerHand()
                        .pcHoverHighlight()
                        .clickable(onClick = onClick)
                } else {
                    Modifier
                },
            )
            .padding(start = 10.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
    ) {
        JobAttachmentScoreBadge(score = job.score, size = 32.dp)
        Column(
            verticalArrangement = Arrangement.spacedBy(1.dp),
            modifier = Modifier.weight(1f),
        ) {
            Text(
                text = headerMeta,
                color = colors.textDim,
                style = type.micro.copy(fontWeight = FontWeight.Medium),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = job.displayTitle,
                color = colors.text,
                style = type.caption.copy(fontSize = 13.5.sp, fontWeight = FontWeight.Medium),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (metaLine.isNotEmpty()) {
                Text(
                    text = metaLine,
                    color = colors.textFaint,
                    style = type.micro.tabular(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .pcPointerHand()
                .pcHoverHighlight()
                .clickable(onClick = onRemove),
        ) {
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = "Remove ${job.displayTitle}",
                tint = colors.textDim,
                modifier = Modifier.size(15.dp),
            )
        }
    }
}

/**
 * Compact Job Context Cards rendered inside a sent Chat message bubble.
 * Tap opens the job on the Jobs Board; long-press preserves message actions.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MessageJobAttachmentsList(
    jobs: List<ChatJobAttachment>,
    isUser: Boolean,
    onOpenJob: ((ChatJobAttachment) -> Unit)?,
    onLongPress: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    if (jobs.isEmpty()) return
    val colors = LocalPcColors.current
    val surfaceBg = if (isUser) colors.bg else colors.surface
    val shape = RoundedCornerShape(12.dp)

    Column(
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = modifier,
    ) {
        for (job in jobs) {
            val headerMeta = remember(job.company, job.status, job.profile) { formatJobHeaderMeta(job) }
            val metaLine = remember(job.salary, job.location, job.remoteType) { job.metaLine }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .widthIn(min = 216.dp, max = 320.dp)
                    .clip(shape)
                    .background(surfaceBg)
                    .border(0.5.dp, colors.hairline, shape)
                    .then(
                        if (onOpenJob != null || onLongPress != null) {
                            Modifier
                                .pcPointerHand()
                                .pcHoverHighlight()
                                .combinedClickable(
                                    onClickLabel = "Open ${job.displayTitle} on Jobs board",
                                    onClick = { onOpenJob?.invoke(job) },
                                    onLongClick = onLongPress,
                                )
                        } else {
                            Modifier
                        },
                    )
                    .padding(start = 10.dp, end = 8.dp, top = 9.dp, bottom = 9.dp),
            ) {
                JobAttachmentScoreBadge(score = job.score, size = 34.dp)
                Column(
                    verticalArrangement = Arrangement.spacedBy(1.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = headerMeta,
                        color = colors.textDim,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = job.displayTitle,
                        color = colors.text,
                        fontSize = 13.5.sp,
                        lineHeight = 18.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (metaLine.isNotEmpty()) {
                        Text(
                            text = metaLine,
                            color = colors.textFaint,
                            style = TabularNumStyle.copy(fontSize = 11.5.sp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (onOpenJob != null) {
                    Icon(
                        imageVector = Icons.Rounded.ChevronRight,
                        contentDescription = null,
                        tint = colors.textFaint,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

/**
 * Lightweight `+` composer attachment sheet (Photos · File · Job).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatAttachPickerSheet(
    canAddFileAttachment: Boolean,
    showJobOption: Boolean,
    attachedJobCount: Int,
    onPickPhotos: () -> Unit,
    onPickFile: () -> Unit,
    onPickJob: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val attachLimitNote = "Max $MAX_ATTACHMENTS attachments reached"
    // Mirrors ChatScreen's message action sheet: 18.dp sheet gutter + 6.dp row inset, so the
    // "Attach" title, icon tiles and chevrons share one left/right edge. No nested PcListCard:
    // its `surface` fill is invisible on the `surface` sheet and double-indents the rows.
    PcBottomSheet(
        onDismissRequest = onDismiss,
        contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 2.dp, bottom = 14.dp),
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(2.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = "Attach",
                style = type.collapsedTitle,
                color = colors.text,
                modifier = Modifier.padding(start = 6.dp, end = 6.dp, bottom = 6.dp),
            )
            AttachPickerRow(
                icon = Icons.Rounded.PhotoLibrary,
                title = "Photos",
                subtitle = if (canAddFileAttachment) "Pick images from gallery" else attachLimitNote,
                enabled = canAddFileAttachment,
                onClick = {
                    onDismiss()
                    onPickPhotos()
                },
            )
            AttachPickerRow(
                icon = Icons.Rounded.Description,
                title = "File",
                subtitle = if (canAddFileAttachment) "PDFs, code, or documents" else attachLimitNote,
                enabled = canAddFileAttachment,
                onClick = {
                    onDismiss()
                    onPickFile()
                },
            )
            if (showJobOption) {
                AttachPickerRow(
                    icon = Icons.Rounded.Work,
                    title = "Job",
                    subtitle = if (attachedJobCount > 0) {
                        "$attachedJobCount attached · pick from Jobs board"
                    } else {
                        "Attach a role with full JD & fit signals"
                    },
                    onClick = {
                        onDismiss()
                        onPickJob()
                    },
                )
            }
        }
    }
}

/** `MessageActionRow`-style row: 38.dp `surfaceRaised` icon tile, title/caption, faint chevron. */
@Composable
private fun AttachPickerRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.45f)
            .clip(RoundedCornerShape(12.dp))
            .pcHoverHighlight(enabled = enabled)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 9.dp),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(38.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(colors.surfaceRaised),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = colors.textDim,
                modifier = Modifier.size(19.dp),
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(1.dp), modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = colors.text,
                style = type.cardTitle,
                maxLines = 1,
            )
            Text(
                text = subtitle,
                color = colors.textFaint,
                style = type.caption,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            imageVector = Icons.Rounded.ChevronRight,
            contentDescription = null,
            tint = colors.textFaint,
            modifier = Modifier.size(18.dp),
        )
    }
}

private enum class JobPickerFilter(val label: String) {
    Top("Top"),
    Saved("Saved"),
    All("All"),
}

/**
 * Searchable bottom sheet for attaching a role from the Jobs board straight into Chat.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatJobPickerSheet(
    jobsRepository: JobsRepository,
    defaultProfile: String,
    canSwitchProfiles: Boolean,
    attachedJobKeys: Set<String>,
    onAttachJob: (ChatJobAttachment) -> Unit,
    onRemoveJob: (profile: String, jobId: Long) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current

    var profile by remember(defaultProfile) {
        mutableStateOf(JobsProfileIds.normalize(defaultProfile) ?: JobsProfileIds.DEFAULT)
    }
    var filter by remember { mutableStateOf(JobPickerFilter.Top) }
    val searchState = rememberTextFieldState()
    val query = searchState.text.toString()

    var jobs by remember { mutableStateOf<List<JobSummary>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var retryNonce by remember { mutableIntStateOf(0) }

    LaunchedEffect(profile, filter, query, retryNonce) {
        if (query.isNotBlank()) delay(220L)
        loading = true
        error = null
        val isLaw = profile == JobsProfileIds.AMRITA
        val res = jobsRepository.search(
            profile = profile,
            query = query,
            savedOnly = filter == JobPickerFilter.Saved,
            compAligned = filter == JobPickerFilter.Top && !isLaw,
            limit = 40,
        )
        when (res) {
            is ApiResult.Success -> {
                jobs = res.data.jobs.orEmpty().distinctBy { it.id }
                loading = false
            }
            is ApiResult.Error -> {
                error = res.message
                loading = false
            }
        }
    }

    PcBottomSheet(
        onDismissRequest = onDismiss,
        contentPadding = PaddingValues(start = PcDimens.ScreenPad, end = PcDimens.ScreenPad, top = 6.dp, bottom = 18.dp),
        desktopMaxWidth = 600.dp,
        containerColor = colors.bg,
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "Attach job",
                    style = type.collapsedTitle,
                    color = colors.text,
                    modifier = Modifier.weight(1f),
                )
                if (canSwitchProfiles) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        PcFilterChip(
                            label = "Ayush",
                            selected = profile == JobsProfileIds.AYUSH,
                            onClick = { profile = JobsProfileIds.AYUSH },
                        )
                        PcFilterChip(
                            label = "Amrita",
                            selected = profile == JobsProfileIds.AMRITA,
                            onClick = { profile = JobsProfileIds.AMRITA },
                        )
                    }
                }
            }

            // Search input
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.surface)
                    .border(0.75.dp, colors.hairline, RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Search,
                    contentDescription = null,
                    tint = colors.textFaint,
                    modifier = Modifier.size(18.dp),
                )
                Box(modifier = Modifier.weight(1f)) {
                    BasicTextField(
                        state = searchState,
                        textStyle = type.body.copy(color = colors.text),
                        cursorBrush = SolidColor(colors.accent),
                        lineLimits = TextFieldLineLimits.SingleLine,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        decorator = { inner ->
                            if (searchState.text.isEmpty()) {
                                Text(
                                    text = "Search company, role, or city…",
                                    color = colors.textFaint,
                                    style = type.body,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            inner()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (searchState.text.isNotEmpty()) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(26.dp)
                            .clip(CircleShape)
                            .clickable { searchState.clearText() },
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Clear search",
                            tint = colors.textDim,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                }
            }

            // Filter row: Top · Saved · All
            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                JobPickerFilter.entries.forEach { entry ->
                    PcFilterChip(
                        label = entry.label,
                        selected = filter == entry,
                        onClick = { filter = entry },
                    )
                }
            }

            // Results list
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 200.dp, max = 420.dp),
            ) {
                when {
                    loading && jobs.isEmpty() -> {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(180.dp),
                        ) {
                            CircularProgressIndicator(
                                color = colors.textDim,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }

                    error != null && jobs.isEmpty() -> {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 32.dp),
                        ) {
                            Text(
                                text = error ?: "Couldn't load jobs",
                                color = colors.textDim,
                                style = type.body,
                            )
                            PcButton(
                                label = "Retry",
                                onClick = { retryNonce += 1 },
                                variant = PcButtonVariant.Subtle,
                                compact = true,
                            )
                        }
                    }

                    jobs.isEmpty() -> {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 36.dp),
                        ) {
                            Text(
                                text = if (query.isNotBlank()) "No matching roles" else "No roles found",
                                color = colors.textFaint,
                                style = type.body,
                            )
                        }
                    }

                    else -> {
                        LazyColumn(
                            verticalArrangement = Arrangement.spacedBy(0.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(PcDimens.RadiusLg))
                                .background(colors.surface),
                        ) {
                            itemsIndexed(
                                items = jobs,
                                key = { _, job -> "${profile}_${job.id}" },
                            ) { index, job ->
                                val attachment = remember(job, profile) { job.toChatJobAttachment(profile) }
                                val isAttached = attachment.key in attachedJobKeys
                                val metaLine = remember(attachment) { attachment.metaLine }
                                Column(modifier = Modifier.fillMaxWidth()) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .pcPointerHand()
                                            .pcHoverHighlight()
                                            .clickable {
                                                if (isAttached) {
                                                    onRemoveJob(attachment.normalizedProfile, attachment.jobId)
                                                } else {
                                                    onAttachJob(attachment)
                                                    onDismiss()
                                                }
                                            }
                                            .padding(horizontal = 14.dp, vertical = 11.dp),
                                    ) {
                                        JobAttachmentScoreBadge(score = attachment.score, size = 34.dp)
                                        Column(
                                            verticalArrangement = Arrangement.spacedBy(1.dp),
                                            modifier = Modifier.weight(1f),
                                        ) {
                                            Text(
                                                text = attachment.displayCompany,
                                                color = colors.textDim,
                                                style = type.caption.copy(fontWeight = FontWeight.Medium),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = attachment.displayTitle,
                                                color = colors.text,
                                                style = type.cardTitle.copy(fontSize = 14.5.sp),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            if (metaLine.isNotEmpty()) {
                                                Text(
                                                    text = metaLine,
                                                    color = colors.textFaint,
                                                    style = type.micro.tabular(),
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }
                                        if (isAttached) {
                                            Box(
                                                contentAlignment = Alignment.Center,
                                                modifier = Modifier
                                                    .size(24.dp)
                                                    .clip(CircleShape)
                                                    .background(colors.accentSoft),
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Rounded.Check,
                                                    contentDescription = "Attached",
                                                    tint = colors.accent,
                                                    modifier = Modifier.size(14.dp),
                                                )
                                            }
                                        }
                                    }
                                    if (index < jobs.lastIndex) {
                                        HorizontalDivider(
                                            thickness = 0.5.dp,
                                            color = colors.hairline,
                                            modifier = Modifier.padding(start = 60.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(2.dp))
        }
    }
}
