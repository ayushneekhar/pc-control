package com.neekhar.watch.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.neekhar.pccontrol.core.storage.AppPrefs
import com.neekhar.pccontrol.core.theme.PcDimens
import com.neekhar.pccontrol.core.theme.PcTheme
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.LocalPcWindowInfo
import com.neekhar.pccontrol.core.ui.PcButton
import com.neekhar.pccontrol.core.ui.PcButtonVariant
import com.neekhar.pccontrol.core.ui.PcCard
import com.neekhar.pccontrol.core.ui.PcConfirmDialog
import com.neekhar.pccontrol.core.ui.PcDesktopTwoColumnRow
import com.neekhar.pccontrol.core.ui.PcEmptyState
import com.neekhar.pccontrol.core.ui.PcFilterChip
import com.neekhar.pccontrol.core.ui.PcIconButton
import com.neekhar.pccontrol.core.ui.PcProgressBar
import com.neekhar.pccontrol.core.ui.PcScaffold
import com.neekhar.pccontrol.core.ui.PcSectionLabel
import com.neekhar.pccontrol.core.ui.PcStatItem
import com.neekhar.pccontrol.core.ui.PcStatStrip
import com.neekhar.pccontrol.core.ui.PcSwitch
import com.neekhar.pccontrol.core.ui.PcTone
import com.neekhar.pccontrol.core.ui.RollingNumberText
import com.neekhar.pccontrol.core.ui.rememberAdaptiveHorizontalPadding
import com.neekhar.pccontrol.feature.watch.downloads.OfflineDownloadStatus
import com.neekhar.pccontrol.feature.watch.downloads.OfflineWatchItem
import com.neekhar.pccontrol.feature.watch.downloads.WatchDownloadManager
import com.neekhar.pccontrol.feature.watch.downloads.WatchDownloadProfile
import com.neekhar.pccontrol.feature.watch.downloads.WatchOfflineHelpers
import kotlinx.coroutines.launch
import java.io.File

/**
 * Dedicated Offline Downloads tab for standalone Watch.
 *
 * Displays total offline storage with tabular numerals, active/paused/failed download queue
 * controls (pause/resume/cancel), completed offline library (tap to play offline, delete),
 * watched cleanup, and Smart Downloads settings.
 */
@Composable
fun WatchDownloadsScreen(
    downloadManager: WatchDownloadManager,
    prefs: AppPrefs,
    onPlayOffline: (OfflineWatchItem) -> Unit,
    onBrowseWatch: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val windowInfo = LocalPcWindowInfo.current
    val useTwoColumn = windowInfo.isDesktopLayout

    val items by downloadManager.items.collectAsStateWithLifecycle()
    val prefsSnap by prefs.current.collectAsStateWithLifecycle()

    val activeItems = remember(items) { items.filter { it.isInProgressOrPaused } }
    val completedItems = remember(items) { items.filter { it.isCompleted } }
    val watchedItems = remember(completedItems) { completedItems.filter { it.isWatched } }
    val totalStorageBytes = remember(items) { downloadManager.totalStorageBytes() }
    val watchedStorageBytes = remember(watchedItems) {
        watchedItems.sumOf { it.downloadedBytes.coerceAtLeast(0L) }
    }
    val downloadingCount = remember(activeItems) {
        activeItems.count { it.status == OfflineDownloadStatus.DOWNLOADING || it.status == OfflineDownloadStatus.QUEUED }
    }

    var pendingDeleteItem by remember { mutableStateOf<OfflineWatchItem?>(null) }
    var confirmDeleteAll by remember { mutableStateOf(false) }

    val (statusText, statusTone) = when {
        downloadingCount > 0 ->
            "$downloadingCount downloading · ${WatchOfflineHelpers.formatBytes(totalStorageBytes)}" to PcTone.Ok
        activeItems.isNotEmpty() ->
            "${activeItems.size} paused · ${WatchOfflineHelpers.formatBytes(totalStorageBytes)}" to PcTone.Warn
        completedItems.isNotEmpty() -> {
            val noun = if (completedItems.size == 1) "title" else "titles"
            "${completedItems.size} $noun ready · ${WatchOfflineHelpers.formatBytes(totalStorageBytes)}" to PcTone.Ok
        }
        else -> "No offline titles" to PcTone.Faint
    }

    val sidePad = rememberAdaptiveHorizontalPadding(
        maxWidth = if (useTwoColumn) 1140.dp else 760.dp,
        wideContent = useTwoColumn,
    )

    PcScaffold(
        modifier = modifier,
        title = "Downloads",
        statusText = statusText,
        statusTone = statusTone,
        showStatusDot = true,
        listState = listState,
        applyNavigationBarPadding = false,
    ) { innerPadding ->
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = sidePad,
                end = sidePad,
                top = innerPadding.calculateTopPadding(),
                bottom = 32.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            item(key = "storage_strip") {
                val storageText = WatchOfflineHelpers.formatBytes(totalStorageBytes)
                val storageParts = storageText.split(" ", limit = 2)
                val storageVal = storageParts.getOrNull(0) ?: "0"
                val storageUnit = storageParts.getOrNull(1)
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    PcStatStrip(
                        items = listOf(
                            PcStatItem(
                                label = "Storage used",
                                value = storageVal,
                                unit = storageUnit,
                            ),
                            PcStatItem(
                                label = "Ready offline",
                                value = completedItems.size.toString(),
                                valueColor = if (completedItems.isNotEmpty()) colors.accent else colors.text,
                            ),
                            PcStatItem(
                                label = "Active",
                                value = activeItems.size.toString(),
                                valueColor = if (downloadingCount > 0) colors.ok else colors.text,
                            ),
                        ),
                    )
                    if (items.isNotEmpty()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (watchedItems.isNotEmpty()) {
                                PcButton(
                                    label = "Free up watched (${WatchOfflineHelpers.formatBytes(watchedStorageBytes)})",
                                    onClick = { downloadManager.freeUpWatchedDownloads() },
                                    variant = PcButtonVariant.Subtle,
                                    icon = Icons.Rounded.DeleteSweep,
                                    compact = true,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            PcButton(
                                label = "Delete all",
                                onClick = { confirmDeleteAll = true },
                                variant = PcButtonVariant.Danger,
                                icon = Icons.Rounded.DeleteOutline,
                                compact = true,
                                modifier = if (watchedItems.isEmpty()) Modifier.fillMaxWidth() else Modifier,
                            )
                        }
                    }
                }
            }

            if (activeItems.isNotEmpty()) {
                item(key = "active_header") {
                    PcSectionLabel(label = "Downloading")
                }
                if (useTwoColumn) {
                    val rows = activeItems.chunked(2)
                    items(
                        items = rows,
                        key = { row -> "act_row:" + row.joinToString(",") { it.jellyfinItemId } },
                    ) { rowItems ->
                        PcDesktopTwoColumnRow(
                            useTwoColumns = true,
                            horizontalGap = 12.dp,
                            left = {
                                val first = rowItems[0]
                                ActiveDownloadCard(
                                    item = first,
                                    onPause = { downloadManager.pauseDownload(first.jellyfinItemId) },
                                    onResume = { downloadManager.resumeDownload(first.jellyfinItemId) },
                                    onCancel = { downloadManager.cancelDownload(first.jellyfinItemId) },
                                )
                            },
                            right = {
                                rowItems.getOrNull(1)?.let { second ->
                                    ActiveDownloadCard(
                                        item = second,
                                        onPause = { downloadManager.pauseDownload(second.jellyfinItemId) },
                                        onResume = { downloadManager.resumeDownload(second.jellyfinItemId) },
                                        onCancel = { downloadManager.cancelDownload(second.jellyfinItemId) },
                                    )
                                }
                            },
                        )
                    }
                } else {
                    items(activeItems, key = { "act:${it.jellyfinItemId}" }) { dl ->
                        ActiveDownloadCard(
                            item = dl,
                            onPause = { downloadManager.pauseDownload(dl.jellyfinItemId) },
                            onResume = { downloadManager.resumeDownload(dl.jellyfinItemId) },
                            onCancel = { downloadManager.cancelDownload(dl.jellyfinItemId) },
                        )
                    }
                }
            }

            if (completedItems.isNotEmpty()) {
                item(key = "completed_header") {
                    PcSectionLabel(label = "Ready offline")
                }
                if (useTwoColumn) {
                    val rows = completedItems.chunked(2)
                    items(
                        items = rows,
                        key = { row -> "done_row:" + row.joinToString(",") { it.jellyfinItemId } },
                    ) { rowItems ->
                        PcDesktopTwoColumnRow(
                            useTwoColumns = true,
                            horizontalGap = 12.dp,
                            left = {
                                val first = rowItems[0]
                                CompletedDownloadCard(
                                    item = first,
                                    onPlay = { onPlayOffline(first) },
                                    onDelete = { pendingDeleteItem = first },
                                )
                            },
                            right = {
                                rowItems.getOrNull(1)?.let { second ->
                                    CompletedDownloadCard(
                                        item = second,
                                        onPlay = { onPlayOffline(second) },
                                        onDelete = { pendingDeleteItem = second },
                                    )
                                }
                            },
                        )
                    }
                } else {
                    items(completedItems, key = { "done:${it.jellyfinItemId}" }) { item ->
                        CompletedDownloadCard(
                            item = item,
                            onPlay = { onPlayOffline(item) },
                            onDelete = { pendingDeleteItem = item },
                        )
                    }
                }
            }

            if (items.isEmpty()) {
                item(key = "empty_downloads") {
                    PcEmptyState(
                        icon = Icons.Rounded.Download,
                        title = "No offline downloads",
                        body = "Download movies or episodes from any title page to watch anywhere without internet.",
                        action = {
                            PcButton(
                                label = "Browse Watch",
                                icon = Icons.Rounded.Movie,
                                variant = PcButtonVariant.Primary,
                                onClick = onBrowseWatch,
                            )
                        },
                    )
                }
            }

            item(key = "smart_downloads_section") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PcSectionLabel(label = "Smart downloads")
                    SmartDownloadsSettingsCard(
                        enabled = prefsSnap.smartDownloadsEnabled,
                        keepCount = prefsSnap.smartDownloadsKeepCount,
                        autoDeleteDays = prefsSnap.smartDownloadsAutoDeleteDays,
                        profile = WatchDownloadProfile.fromWire(prefsSnap.watchDownloadProfile),
                        onToggleEnabled = { enabled ->
                            scope.launch { prefs.setSmartDownloadsConfig(enabled = enabled) }
                        },
                        onSelectKeepCount = { count ->
                            scope.launch { prefs.setSmartDownloadsConfig(keepCount = count) }
                        },
                        onSelectAutoDeleteDays = { days ->
                            scope.launch { prefs.setSmartDownloadsConfig(autoDeleteDays = days) }
                        },
                        onSelectProfile = { profile ->
                            scope.launch { prefs.setWatchDownloadProfile(profile.wire) }
                        },
                    )
                }
            }
        }
    }

    pendingDeleteItem?.let { item ->
        val label = if (!item.subtitle.isNullOrBlank()) "${item.title} (${item.subtitle})" else item.title
        PcConfirmDialog(
            title = "Delete offline download",
            message = "Remove \"$label\" from this device?",
            confirmLabel = "Delete",
            dismissLabel = "Cancel",
            confirmVariant = PcButtonVariant.Danger,
            onConfirm = {
                downloadManager.deleteDownload(item.jellyfinItemId)
                pendingDeleteItem = null
            },
            onDismiss = { pendingDeleteItem = null },
        )
    }

    if (confirmDeleteAll) {
        PcConfirmDialog(
            title = "Delete all offline downloads",
            message = "Remove all ${items.size} offline downloads (${WatchOfflineHelpers.formatBytes(totalStorageBytes)}) from this device?",
            confirmLabel = "Delete all",
            dismissLabel = "Cancel",
            confirmVariant = PcButtonVariant.Danger,
            onConfirm = {
                downloadManager.deleteAllDownloads()
                confirmDeleteAll = false
            },
            onDismiss = { confirmDeleteAll = false },
        )
    }
}

@Composable
private fun ActiveDownloadCard(
    item: OfflineWatchItem,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit,
) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    val isDownloading = item.status == OfflineDownloadStatus.DOWNLOADING
    val isQueued = item.status == OfflineDownloadStatus.QUEUED
    val isFailed = item.status == OfflineDownloadStatus.FAILED
    val barColor = if (isFailed) colors.bad else colors.accent
    val showRollingPct = (item.isTranscoding && item.progressPercent > 0) ||
        (!item.isTranscoding && item.totalBytes > 0L)

    val statusLine = if (item.isTranscoding) {
        val prof = item.profileBadgeLabel ?: "NVENC"
        if (item.progressPercent > 0) "Encoding $prof on PC" else "Encoding $prof on PC…"
    } else {
        val transport = item.activeTransport?.takeIf { it.isNotBlank() }
        val spd = WatchOfflineHelpers.formatSpeed(item.speedBytesPerSec)
        val sizePart = when {
            item.totalBytes > 0L ->
                "${WatchOfflineHelpers.formatBytes(item.downloadedBytes)} / ${WatchOfflineHelpers.formatBytes(item.totalBytes)}"
            item.downloadedBytes > 0L ->
                WatchOfflineHelpers.formatBytes(item.downloadedBytes)
            else -> null
        }
        buildList {
            when (item.status) {
                OfflineDownloadStatus.DOWNLOADING -> {
                    if (transport != null) {
                        add(transport)
                        item.profileBadgeLabel?.let { add(it) }
                        if (spd.isNotEmpty()) add(spd)
                        if (sizePart != null) add(sizePart) else if (spd.isEmpty()) add("Downloading")
                    } else {
                        add(item.profileBadgeLabel?.let { "Downloading $it" } ?: "Downloading")
                        if (spd.isNotEmpty()) add(spd)
                        if (sizePart != null) add(sizePart)
                    }
                }
                OfflineDownloadStatus.QUEUED -> {
                    add(item.profileBadgeLabel?.let { "Queued ($it)" } ?: "Queued")
                    if (transport != null) add(transport)
                    if (sizePart != null) add(sizePart)
                }
                OfflineDownloadStatus.PAUSED -> {
                    add("Paused")
                    if (sizePart != null) add(sizePart)
                }
                OfflineDownloadStatus.FAILED -> {
                    add(item.errorMessage ?: "Failed")
                    if (sizePart != null) add(sizePart)
                }
                OfflineDownloadStatus.COMPLETED -> {
                    add("Downloaded")
                    if (sizePart != null) add(sizePart)
                }
            }
        }.joinToString(" · ")
    }

    PcCard(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(14.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = item.title,
                        color = colors.text,
                        style = type.cardTitle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    item.subtitle?.takeIf { it.isNotBlank() }?.let { sub ->
                        Text(
                            text = sub,
                            color = colors.textDim,
                            style = type.caption.tabular(),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = statusLine,
                        color = if (isFailed) colors.bad else colors.textFaint,
                        style = type.micro.tabular(),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (showRollingPct) {
                    RollingNumberText(
                        text = "${item.progressPercent}%",
                        color = if (isFailed) colors.bad else colors.accent,
                        style = type.caption.copy(fontWeight = FontWeight.SemiBold),
                        label = "watchDlPct",
                    )
                }
            }

            PcProgressBar(
                progress = item.progressFraction,
                color = barColor,
                height = 4.dp,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (isDownloading || isQueued) {
                    PcButton(
                        label = "Pause",
                        onClick = onPause,
                        variant = PcButtonVariant.Subtle,
                        icon = Icons.Rounded.Pause,
                        compact = true,
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    PcButton(
                        label = "Resume",
                        onClick = onResume,
                        variant = PcButtonVariant.Primary,
                        icon = Icons.Rounded.PlayArrow,
                        compact = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                PcButton(
                    label = "Cancel",
                    onClick = onCancel,
                    variant = PcButtonVariant.Danger,
                    icon = Icons.Rounded.Close,
                    compact = true,
                )
            }
        }
    }
}

@Composable
private fun CompletedDownloadCard(
    item: OfflineWatchItem,
    onPlay: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    val localArt = remember(item.localStillPath, item.localPosterPath) {
        item.localStillPath?.takeIf { File(it).isFile }
            ?: item.localPosterPath?.takeIf { File(it).isFile }
    }
    val sizeText = WatchOfflineHelpers.formatBytes(item.downloadedBytes.coerceAtLeast(item.totalBytes))
    val metaLine = buildList {
        item.subtitle?.takeIf { it.isNotBlank() }?.let { add(it) }
        item.profileBadgeLabel?.let { add(it) }
        add(sizeText)
        if (item.isWatched) add("Watched")
        if (item.subtitles.isNotEmpty()) {
            add("${item.subtitles.size} sub${if (item.subtitles.size == 1) "" else "s"}")
        }
    }.joinToString(" · ")

    PcCard(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(12.dp),
        onClick = onPlay,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .width(96.dp)
                    .aspectRatio(16f / 9f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(colors.surfaceRaised),
                contentAlignment = Alignment.Center,
            ) {
                if (localArt != null) {
                    AsyncImage(
                        model = File(localArt),
                        contentDescription = item.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Icon(
                        imageVector = if (item.mediaType == "episode") Icons.Rounded.Tv else Icons.Rounded.Movie,
                        contentDescription = null,
                        tint = colors.textFaint,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.65f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = "Play offline",
                        tint = Color.White,
                        modifier = Modifier.size(18.dp),
                    )
                }
                if (item.resumeProgressFraction > 0.02f) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .fillMaxWidth()
                            .height(3.dp)
                            .background(Color.White.copy(alpha = 0.25f)),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(item.resumeProgressFraction)
                                .fillMaxHeight()
                                .background(colors.accent),
                        )
                    }
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = item.title,
                    color = colors.text,
                    style = type.cardTitle.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = metaLine,
                    color = colors.textDim,
                    style = type.caption.tabular(),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            PcIconButton(
                icon = Icons.Rounded.DeleteOutline,
                contentDescription = "Delete download",
                tint = colors.textFaint,
                onClick = onDelete,
            )
        }
    }
}

@Composable
private fun SmartDownloadsSettingsCard(
    enabled: Boolean,
    keepCount: Int,
    autoDeleteDays: Int,
    profile: WatchDownloadProfile,
    onToggleEnabled: (Boolean) -> Unit,
    onSelectKeepCount: (Int) -> Unit,
    onSelectAutoDeleteDays: (Int) -> Unit,
    onSelectProfile: (WatchDownloadProfile) -> Unit,
) {
    val colors = PcTheme.colors
    val type = PcTheme.type

    PcCard(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(14.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.AutoAwesome,
                    contentDescription = null,
                    tint = if (enabled) colors.accent else colors.textDim,
                    modifier = Modifier.size(20.dp),
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "Auto-download next episodes",
                        color = colors.text,
                        style = type.cardTitle,
                    )
                    Text(
                        text = "On unmetered Wi-Fi + Tailscale, keep upcoming episodes ready and clean up watched copies.",
                        color = colors.textDim,
                        style = type.caption,
                    )
                }
                PcSwitch(
                    checked = enabled,
                    onCheckedChange = onToggleEnabled,
                )
            }

            if (enabled) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "Keep ahead per series",
                        color = colors.textDim,
                        style = type.caption,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(1, 2, 3, 5).forEach { count ->
                            PcFilterChip(
                                label = "$count ep",
                                selected = keepCount == count,
                                onClick = { onSelectKeepCount(count) },
                            )
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "Auto-delete watched copies",
                        color = colors.textDim,
                        style = type.caption,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(0 to "Never", 1 to "1d", 3 to "3d", 7 to "7d").forEach { (days, label) ->
                            PcFilterChip(
                                label = label,
                                selected = autoDeleteDays == days,
                                onClick = { onSelectAutoDeleteDays(days) },
                            )
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "Default quality",
                        color = colors.textDim,
                        style = type.caption,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        WatchDownloadProfile.entries.forEach { option ->
                            PcFilterChip(
                                label = when (option) {
                                    WatchDownloadProfile.P1080 -> "1080p"
                                    WatchDownloadProfile.P720 -> "720p"
                                    WatchDownloadProfile.ORIGINAL -> "Original"
                                },
                                selected = profile == option,
                                onClick = { onSelectProfile(option) },
                            )
                        }
                    }
                }
            }
        }
    }
}
