package com.neekhar.pccontrol.feature.system

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.MonoTextStyle
import com.neekhar.pccontrol.core.theme.PcDimens
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.LocalPcWindowInfo
import com.neekhar.pccontrol.core.ui.PcAnimatedVisibility
import com.neekhar.pccontrol.core.ui.PcCard
import com.neekhar.pccontrol.core.ui.PcContentCrossfade
import com.neekhar.pccontrol.core.ui.PcDesktopTwoColumnRow
import com.neekhar.pccontrol.core.ui.PcErrorBanner
import com.neekhar.pccontrol.core.ui.PcListCard
import com.neekhar.pccontrol.core.ui.PcListRow
import com.neekhar.pccontrol.core.ui.PcMotion
import com.neekhar.pccontrol.core.ui.PcSectionLabel
import com.neekhar.pccontrol.core.ui.PcTone
import com.neekhar.pccontrol.core.ui.RollingNumberText
import com.neekhar.pccontrol.core.ui.pcHorizontalWheelScroll
import com.neekhar.pccontrol.core.ui.pcHoverHighlight
import com.neekhar.pccontrol.core.ui.pcPointerHand
import com.neekhar.pccontrol.core.ui.pcTextCursor
import com.neekhar.pccontrol.core.ui.rememberAdaptiveHorizontalPadding
import com.neekhar.pccontrol.core.ui.rememberReducedMotion
import com.neekhar.pccontrol.feature.home.PcFormatters
import java.util.Locale
import kotlin.math.roundToInt

@Immutable
data class VitalsUiState(
    val vitals: VitalsResponse? = null,
    val history: List<VitalsHistPoint> = emptyList(),
    val error: String? = null,
    val isLive: Boolean = false,
    val showProcesses: Boolean = false,
    val processQuery: String = "",
    val sortKey: ProcessSortKey = ProcessSortKey.CPU,
    val sortDescending: Boolean = true,
) {
    val statusText: String?
        get() = vitals?.let {
            val timestamp = it.t.takeIf { t -> t > 0.0 } ?: history.lastOrNull()?.t
            val sample = timestamp?.takeIf { t -> t > 0.0 }?.let { t ->
                PcFormatters.formatClock(t.toLong()) + ":%02d".format(Locale.US, t.toLong() % 60)
            }
            when {
                isLive -> "Live · every 2 s" + (sample?.let { time -> " · $time" } ?: "")
                sample != null -> "Stale · last sample $sample"
                else -> "Waiting for a fresh sample"
            }
        }

    val statusTone: PcTone
        get() = if (isLive) PcTone.Ok else PcTone.Warn
}

@Composable
fun VitalsTab(
    state: VitalsUiState,
    onToggleProcesses: (Boolean) -> Unit,
    onProcessQueryChange: (String) -> Unit,
    onSelectSort: (ProcessSortKey) -> Unit,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    topPadding: Dp = 4.dp,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val windowInfo = LocalPcWindowInfo.current
    val useDesktopDashboard = windowInfo.isDesktopLayout
    val sidePad = rememberAdaptiveHorizontalPadding(
        maxWidth = if (useDesktopDashboard) 1240.dp else 1040.dp,
        wideContent = true,
    )
    val v = state.vitals

    PcContentCrossfade(
        targetState = v != null,
        durationMillis = PcMotion.CrossfadeSkeleton,
        label = "vitalsContentCrossfade",
        modifier = modifier
            .fillMaxSize()
            .background(colors.bg),
    ) { hasVitals ->
        if (!hasVitals) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(
                        start = sidePad,
                        end = sidePad,
                        top = topPadding,
                        bottom = PcDimens.Space8,
                    ),
                verticalArrangement = Arrangement.spacedBy(PcDimens.Space3),
            ) {
                if (state.error != null) {
                    PcErrorBanner(
                        title = "Can't reach /vitals",
                        message = state.error,
                        tone = PcTone.Bad,
                    )
                } else {
                    PcCard {
                        Text(
                            text = "Connecting to vitals…",
                            color = colors.textDim,
                            style = type.body,
                        )
                    }
                }
            }
            return@PcContentCrossfade
        }

        val currentVitals = v ?: return@PcContentCrossfade
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .background(colors.bg),
            contentPadding = PaddingValues(
                start = sidePad,
                end = sidePad,
                top = topPadding,
                bottom = PcDimens.Space8,
            ),
            verticalArrangement = Arrangement.spacedBy(PcDimens.Space3),
        ) {
            // 1. CPU Hero + Network (side-by-side on desktop; stacked on phone)
            if (useDesktopDashboard) {
                item(key = "desktop_cpu_network") {
                    PcDesktopTwoColumnRow(
                        useTwoColumns = true,
                        leftWeight = 1.3f,
                        rightWeight = 1f,
                        horizontalGap = PcDimens.Space4,
                        left = {
                            CpuHeroCard(vitals = currentVitals, history = state.history)
                        },
                        right = {
                            NetworkVitalsSection(
                                vitals = currentVitals,
                                history = state.history,
                                topSpacer = false,
                            )
                        },
                    )
                }
            } else {
                item(key = "cpu_hero") {
                    CpuHeroCard(vitals = currentVitals, history = state.history)
                }
            }

            item(key = "resources") {
                val columns = when {
                    LocalDensity.current.fontScale >= 1.5f -> 1
                    windowInfo.isExpanded -> 4
                    else -> 2
                }
                val gpu = currentVitals.gpu
                val vram = gpu?.takeIf { it.memTotal > 0 }
                val metrics = listOf(
                    memoryReading("Memory", currentVitals.mem),
                    memoryReading("Swap", currentVitals.swap),
                    ResourceReading(
                        "GPU", gpu?.let { "${it.util.roundToInt()}%" }, gpu?.util,
                        gpu?.let { "${it.temp.roundToInt()}°C · ${it.power.roundToInt()} W" },
                    ),
                    ResourceReading(
                        "VRAM", vram?.let { gigabytes(it.memUsed / 1024.0) },
                        vram?.let { it.memUsed / it.memTotal * 100 },
                        vram?.let { "of ${gigabytes(it.memTotal / 1024.0)}" },
                    ),
                )
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PcSectionLabel(label = "Resources", prominent = true)
                    PcCard {
                        metrics.chunked(columns).forEachIndexed { index, row ->
                            if (index > 0) {
                                HorizontalDivider(Modifier.padding(vertical = 14.dp), color = colors.hairline)
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                                row.forEach { reading -> MetricTile(reading, Modifier.weight(1f)) }
                            }
                        }
                    }
                }
            }

            // 4-7. Temperatures + Power/I/O + Disks (2-column telemetry grid on desktop)
            val temps = ServiceHelpers.sortedTemperatures(currentVitals.temps)
            if (useDesktopDashboard) {
                item(key = "desktop_temps_disks") {
                    PcDesktopTwoColumnRow(
                        useTwoColumns = true,
                        leftWeight = 0.9f,
                        rightWeight = 1.1f,
                        horizontalGap = PcDimens.Space4,
                        verticalGap = PcDimens.Space3,
                        left = {
                            if (temps.isNotEmpty()) {
                                Column(verticalArrangement = Arrangement.spacedBy(PcDimens.Space2)) {
                                    PcSectionLabel(label = "Temperatures")
                                    PcListCard {
                                        temps.forEachIndexed { idx, (key, tempC) ->
                                            val targetTempColor = when {
                                                tempC >= 85.0 -> colors.bad
                                                tempC >= 70.0 -> colors.warn
                                                else -> colors.text
                                            }
                                            val tempColor by animateColorAsState(
                                                targetValue = targetTempColor,
                                                animationSpec = PcMotion.fadeSpec(PcMotion.FadeStandard, rememberReducedMotion()),
                                                label = "vitalsTempColorDesk_$key",
                                            )
                                            PcListRow(
                                                title = ServiceHelpers.prettyTempLabel(key),
                                                trailingContent = {
                                                    Row(verticalAlignment = Alignment.Bottom) {
                                                        RollingNumberText(
                                                            text = "${tempC.roundToInt()}",
                                                            color = tempColor,
                                                            style = type.cardTitle.tabular().copy(fontWeight = FontWeight.Medium),
                                                            textAlign = TextAlign.End,
                                                        )
                                                        Text(
                                                            text = "°C",
                                                            color = colors.textDim,
                                                            style = type.caption.tabular(),
                                                        )
                                                    }
                                                },
                                                showChevron = false,
                                                showDivider = idx < temps.lastIndex,
                                            )
                                        }
                                    }
                                }
                            }
                        },
                        right = {
                            Column(verticalArrangement = Arrangement.spacedBy(PcDimens.Space2)) {
                                PcSectionLabel(label = "Power & I/O")
                                PcListCard {
                                    PcListRow(
                                        title = "Battery",
                                        subtitle = currentVitals.bat?.let { if (it.plugged) "Plugged in" else "On battery" } ?: "No battery",
                                        trailingContent = {
                                            RollingNumberText(
                                                text = currentVitals.bat?.let { "${it.pct.roundToInt()}%" } ?: "–",
                                                color = colors.textDim,
                                                style = type.caption.tabular(),
                                                textAlign = TextAlign.End,
                                            )
                                        },
                                        showChevron = false,
                                        showDivider = true,
                                    )
                                    PcListRow(
                                        title = "Disk I/O",
                                        trailingContent = {
                                            RollingNumberText(
                                                text = "↓ ${PcFormatters.formatRate(currentVitals.diskIo.r)} · ↑ ${PcFormatters.formatRate(currentVitals.diskIo.w)}",
                                                color = colors.textDim,
                                                style = type.caption.tabular(),
                                                textAlign = TextAlign.End,
                                            )
                                        },
                                        showChevron = false,
                                        showDivider = false,
                                    )
                                }
                            }
                            DisksVitalsSection(disks = currentVitals.disks, topSpacer = false)
                        },
                    )
                }
            } else {
                if (temps.isNotEmpty()) {
                    item(key = "temps_section") {
                        Column(
                            modifier = Modifier.padding(top = PcDimens.Space3),
                            verticalArrangement = Arrangement.spacedBy(PcDimens.Space2),
                        ) {
                            PcSectionLabel(label = "Temperatures")
                            PcListCard {
                                temps.forEachIndexed { idx, (key, tempC) ->
                                    val targetTempColor = when {
                                        tempC >= 85.0 -> colors.bad
                                        tempC >= 70.0 -> colors.warn
                                        else -> colors.text
                                    }
                                    val tempColor by animateColorAsState(
                                        targetValue = targetTempColor,
                                        animationSpec = PcMotion.fadeSpec(PcMotion.FadeStandard, rememberReducedMotion()),
                                        label = "vitalsTempColor_$key",
                                    )
                                    PcListRow(
                                        title = ServiceHelpers.prettyTempLabel(key),
                                        trailingContent = {
                                            Row(verticalAlignment = Alignment.Bottom) {
                                                RollingNumberText(
                                                    text = "${tempC.roundToInt()}",
                                                    color = tempColor,
                                                    style = type.cardTitle.tabular().copy(fontWeight = FontWeight.Medium),
                                                    textAlign = TextAlign.End,
                                                )
                                                Text(
                                                    text = "°C",
                                                    color = colors.textDim,
                                                    style = type.caption.tabular(),
                                                )
                                            }
                                        },
                                        showChevron = false,
                                        showDivider = idx < temps.lastIndex,
                                    )
                                }
                            }
                        }
                    }
                }

                // 5. Power & I/O
                item(key = "power_io") {
                    Column(
                        modifier = Modifier.padding(top = PcDimens.Space3),
                        verticalArrangement = Arrangement.spacedBy(PcDimens.Space2),
                    ) {
                        PcSectionLabel(label = "Power & I/O")
                        PcListCard {
                            PcListRow(
                                title = "Battery",
                                subtitle = currentVitals.bat?.let { if (it.plugged) "Plugged in" else "On battery" } ?: "No battery",
                                trailingContent = {
                                    RollingNumberText(
                                        text = currentVitals.bat?.let { "${it.pct.roundToInt()}%" } ?: "–",
                                        color = colors.textDim,
                                        style = type.caption.tabular(),
                                        textAlign = TextAlign.End,
                                    )
                                },
                                showChevron = false,
                                showDivider = true,
                            )
                            PcListRow(
                                title = "Disk I/O",
                                trailingContent = {
                                    RollingNumberText(
                                        text = "↓ ${PcFormatters.formatRate(currentVitals.diskIo.r)} · ↑ ${PcFormatters.formatRate(currentVitals.diskIo.w)}",
                                        color = colors.textDim,
                                        style = type.caption.tabular(),
                                        textAlign = TextAlign.End,
                                    )
                                },
                                showChevron = false,
                                showDivider = false,
                            )
                        }
                    }
                }

                // 6. Network
                item(key = "network") {
                    NetworkVitalsSection(vitals = currentVitals, history = state.history)
                }

                // 7. Disks
                item(key = "disks") {
                    DisksVitalsSection(disks = currentVitals.disks)
                }
            }

            // 8. Top Processes
            item(key = "processes") {
                ProcessesVitalsSection(
                    state = state,
                    onToggleProcesses = onToggleProcesses,
                    onProcessQueryChange = onProcessQueryChange,
                    onSelectSort = onSelectSort,
                )
            }
        }
    }
}

@Composable
private fun CpuHeroCard(
    vitals: VitalsResponse,
    history: List<VitalsHistPoint>,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val reducedMotion = rememberReducedMotion()
    val trace = remember(history) { cpuTrace(history) }
    val cpuValues = trace.values
    val cpuHeroColor by animateColorAsState(
        targetValue = if (vitals.cpu >= 80.0) colors.warn else colors.text,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeStandard, reducedMotion),
        label = "cpuHeroColor",
    )

    PcCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Bottom,
        ) {
            Column {
                Text(
                    text = "CPU",
                    style = type.sectionLabel,
                )
                Row(verticalAlignment = Alignment.Bottom) {
                    RollingNumberText(
                        text = "${vitals.cpu.roundToInt()}",
                        color = cpuHeroColor,
                        style = type.metricHero,
                        label = "cpuHeroRoll",
                    )
                    Text(
                        text = "%",
                        color = colors.textDim,
                        style = type.metricValue.copy(fontWeight = FontWeight.Normal),
                        modifier = Modifier.padding(start = 2.dp, bottom = 6.dp),
                    )
                }
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = "${vitals.percpu.size} threads",
                    color = colors.textDim,
                    style = type.caption.tabular(),
                )
                RollingNumberText(
                    text = vitals.freq?.let { String.format(Locale.US, "%.2f GHz", it / 1000.0) } ?: "–",
                    color = colors.textFaint,
                    style = type.caption.tabular(),
                    textAlign = TextAlign.End,
                    label = "cpuFreqRoll",
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        val cpuSparkMax = remember(cpuValues) { computeCpuSparklineMax(cpuValues, maxPoints = cpuValues.size) }
        VitalsSparkline(
            series = listOf(
                SparklineSeries(
                    values = cpuValues,
                    color = colors.text,
                    strokeWidthDp = 1.9f,
                ),
            ),
            baselineColor = colors.hairline,
            dotColor = colors.accent,
            maxValue = cpuSparkMax,
            maxPoints = cpuValues.size,
            height = 48.dp,
        )

        trace.peak?.let { peak ->
            Text(
                text = if (trace.seconds > 0) "Last ${trace.seconds} s · peak ${peak.roundToInt()}%"
                    else "Latest sample · ${peak.roundToInt()}%",
                style = type.caption.tabular(),
                modifier = Modifier.padding(top = 6.dp),
            )
        }
        if (vitals.load.isNotEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))
            RollingNumberText(
                text = "Load ${vitals.load.joinToString(" ") { String.format(Locale.US, "%.2f", it) }}",
                color = colors.textFaint,
                style = type.caption.tabular(),
                label = "cpuLoadRoll",
            )
        }
    }
}

internal data class CpuTrace(val values: List<Double?>, val seconds: Int, val peak: Double?)

internal fun cpuTrace(history: List<VitalsHistPoint>): CpuTrace {
    val end = history.lastOrNull()?.t ?: return CpuTrace(emptyList(), 0, null)
    val samples = history.filter { it.t > 0 && end - it.t in 0.0..60.0 && it.cpu.isFinite() }
    val start = samples.firstOrNull()?.t ?: return CpuTrace(emptyList(), 0, null)
    val seconds = (end - start).roundToInt()
    // Place samples on the actual timeline. Break the path across missed polls.
    val values = mutableListOf<Double?>()
    var previous = start
    for (sample in samples) {
        val gap = sample.t - previous
        if (gap > 4.0) repeat((gap / 2).roundToInt() - 1) { values.add(null) }
        values.add(sample.cpu)
        previous = sample.t
    }
    return CpuTrace(values, seconds, samples.maxOf { it.cpu })
}

private data class ResourceReading(val label: String, val value: String?, val percent: Double?, val detail: String?)

private fun gigabytes(value: Double) = String.format(Locale.US, "%.1f GB", value)

private fun memoryReading(label: String, mem: MemInfo): ResourceReading {
    if (mem.total <= 0L) return ResourceReading(label, null, null, null)
    val gib = 1024.0 * 1024.0 * 1024.0
    return ResourceReading(label, gigabytes(mem.used / gib), mem.pct, "of ${gigabytes(mem.total / gib)}")
}

@Composable
private fun MetricTile(reading: ResourceReading, modifier: Modifier) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val fill = if (reading.label != "GPU" && (reading.percent ?: 0.0) >= 85.0) colors.warn else colors.text
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(reading.label, style = type.sectionLabel)
        RollingNumberText(
            text = reading.value ?: "–",
            color = fill,
            style = type.metricValue,
            label = "resource_${reading.label}",
        )
        if (reading.percent != null) {
            VitalsProgressBar(
                percent = reading.percent,
                trackColor = vitalsProgressTrackColor(),
                fillColor = fill,
                height = 4.dp,
            )
        } else {
            Spacer(Modifier.height(4.dp))
        }
        Text(reading.detail ?: "Unavailable", style = type.caption.tabular())
    }
}

@Composable
private fun NetworkVitalsSection(
    vitals: VitalsResponse,
    history: List<VitalsHistPoint>,
    topSpacer: Boolean = true,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val nics = vitals.nics.entries.toList()
    val totalRx = nics.sumOf { it.value.rx }
    val totalTx = nics.sumOf { it.value.tx }
    val activeNics = nics.filter { it.value.rx + it.value.tx > 1024.0 }
    val rxSeries = remember(history) { history.map { it.rx } }
    val txSeries = remember(history) { history.map { it.tx } }

    Column(
        modifier = if (topSpacer) Modifier.padding(top = PcDimens.Space3) else Modifier,
        verticalArrangement = Arrangement.spacedBy(PcDimens.Space2),
    ) {
        PcSectionLabel(label = "Network")
        PcCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                RollingNumberText(
                    text = "↓ ${PcFormatters.formatRate(totalRx)}",
                    color = colors.text,
                    style = type.collapsedTitle.tabular().copy(fontWeight = FontWeight.Medium),
                    label = "networkRxRoll",
                )
                RollingNumberText(
                    text = "↑ ${PcFormatters.formatRate(totalTx)}",
                    color = colors.textDim,
                    style = type.body.tabular().copy(fontWeight = FontWeight.Medium),
                    label = "networkTxRoll",
                )
                Text(
                    text = if (activeNics.isNotEmpty()) activeNics.joinToString(", ") { it.key } else "idle",
                    color = colors.textFaint,
                    style = type.caption,
                    textAlign = TextAlign.End,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            VitalsSparkline(
                series = listOf(
                    SparklineSeries(values = rxSeries, color = colors.text, strokeWidthDp = 1.7f),
                    SparklineSeries(values = txSeries, color = colors.textFaint, strokeWidthDp = 1.4f),
                ),
                baselineColor = colors.hairline,
                dotColor = colors.accent,
                height = 38.dp,
            )

            if (nics.isNotEmpty()) {
                Spacer(modifier = Modifier.height(10.dp))
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    nics.forEach { (name, stats) ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = name,
                                color = colors.text,
                                style = MonoTextStyle.copy(
                                    fontSize = type.caption.fontSize,
                                    lineHeight = type.caption.lineHeight,
                                ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Icon(
                                imageVector = Icons.Rounded.ArrowDownward,
                                contentDescription = null,
                                tint = colors.textDim,
                                modifier = Modifier.size(13.dp),
                            )
                            Text(
                                text = PcFormatters.formatRate(stats.rx),
                                color = colors.textDim,
                                style = type.caption.tabular(),
                                textAlign = TextAlign.End,
                                modifier = Modifier.width(78.dp),
                            )
                            Icon(
                                imageVector = Icons.Rounded.ArrowUpward,
                                contentDescription = null,
                                tint = colors.textDim,
                                modifier = Modifier.size(13.dp),
                            )
                            Text(
                                text = PcFormatters.formatRate(stats.tx),
                                color = colors.textDim,
                                style = type.caption.tabular(),
                                textAlign = TextAlign.End,
                                modifier = Modifier.width(78.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DisksVitalsSection(
    disks: List<DiskUsage>,
    topSpacer: Boolean = true,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val trackColor = vitalsProgressTrackColor()
    Column(
        modifier = if (topSpacer) Modifier.padding(top = PcDimens.Space3) else Modifier,
        verticalArrangement = Arrangement.spacedBy(PcDimens.Space2),
    ) {
        PcSectionLabel(label = "Disks")
        PcCard {
            if (disks.isEmpty()) {
                Text(
                    text = "No disks reported.",
                    color = colors.textFaint,
                    style = type.caption,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    disks.forEach { disk ->
                        val shortName = if (disk.mount == "/") "/" else disk.mount.substringAfterLast('/')
                        val fillColor = when {
                            disk.pct >= 90.0 -> colors.bad
                            disk.pct >= 80.0 -> colors.warn
                            else -> colors.text
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = if (shortName == disk.mount) disk.mount else "$shortName · ${disk.mount}",
                                    color = colors.text,
                                    style = type.body,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "${PcFormatters.formatBytes(disk.used)} / ${PcFormatters.formatBytes(disk.total)}",
                                    color = colors.textDim,
                                    style = type.caption.tabular(),
                                )
                            }
                            VitalsProgressBar(
                                percent = disk.pct,
                                trackColor = trackColor,
                                fillColor = fillColor,
                                height = 4.dp,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ProcessesVitalsSection(
    state: VitalsUiState,
    onToggleProcesses: (Boolean) -> Unit,
    onProcessQueryChange: (String) -> Unit,
    onSelectSort: (ProcessSortKey) -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val reducedMotion = rememberReducedMotion()
    val allProcs = state.vitals?.procs
    val chevronRotation by animateFloatAsState(
        targetValue = if (state.showProcesses) 180f else 0f,
        animationSpec = PcMotion.snappySpec(reducedMotion),
        label = "top_processes_chevron",
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = PcDimens.Space3)
            .animateContentSize(animationSpec = PcMotion.gentleSpec(reducedMotion)),
        verticalArrangement = Arrangement.spacedBy(PcDimens.Space2),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 44.dp)
                .clip(RoundedCornerShape(8.dp))
                .pcHoverHighlight()
                .clickable(role = Role.Button) { onToggleProcesses(!state.showProcesses) }
                .padding(horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = "Top processes",
                style = type.sectionLabel,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (state.showProcesses && allProcs != null) {
                Text(
                    text = "${allProcs.size}",
                    color = colors.textFaint,
                    style = type.caption.tabular(),
                )
            }
            Icon(
                imageVector = Icons.Rounded.KeyboardArrowDown,
                contentDescription = if (state.showProcesses) "Collapse top processes" else "Expand top processes",
                tint = colors.textDim,
                modifier = Modifier
                    .size(20.dp)
                    .rotate(chevronRotation),
            )
        }

        PcAnimatedVisibility(
            visible = state.showProcesses,
            label = "topProcessesExpand",
        ) {
            PcContentCrossfade(
                targetState = allProcs != null,
                durationMillis = PcMotion.CrossfadeSkeleton,
                label = "topProcessesCrossfade",
            ) { loaded ->
                if (!loaded) {
                    PcCard {
                        Text(
                            text = "Sampling processes…",
                            color = colors.textDim,
                            style = type.body,
                        )
                    }
                } else {
                    val procsList = allProcs ?: return@PcContentCrossfade
                    val (shown, filteredCount) = remember(procsList, state.processQuery, state.sortKey, state.sortDescending) {
                        ServiceHelpers.filterAndSortProcesses(
                            processes = procsList,
                            query = state.processQuery,
                            sortKey = state.sortKey,
                            descending = state.sortDescending,
                        )
                    }

                    PcCard {
                        // Search box
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(38.dp)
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
                                    modifier = Modifier.size(16.dp),
                                )
                                Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                                    if (state.processQuery.isEmpty()) {
                                        Text(
                                            text = "Filter name, command or PID",
                                            color = colors.textFaint,
                                            style = type.caption,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    BasicTextField(
                                        value = state.processQuery,
                                        onValueChange = onProcessQueryChange,
                                        singleLine = true,
                                        textStyle = type.body.tabular().copy(color = colors.text),
                                        cursorBrush = SolidColor(colors.accent),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .pcTextCursor(),
                                    )
                                }
                                if (state.processQuery.isNotEmpty()) {
                                    IconButton(
                                        onClick = { onProcessQueryChange("") },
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
                            Text(
                                text = "$filteredCount/${procsList.size}",
                                color = colors.textFaint,
                                style = type.caption.tabular(),
                            )
                        }

                        Spacer(modifier = Modifier.height(10.dp))

                        // Sort chips
                        val sortScroll = rememberScrollState()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .pcHorizontalWheelScroll(sortScroll)
                                .horizontalScroll(sortScroll),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            ProcessSortKey.entries.forEach { key ->
                                val selected = key == state.sortKey
                                val arrow = if (!selected) "" else if (state.sortDescending) " ▾" else " ▴"
                                Box(
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .background(if (selected) colors.accentSoft else Color.Transparent)
                                        .border(
                                            width = 0.5.dp,
                                            color = if (selected) colors.accent else colors.hairline,
                                            shape = CircleShape,
                                        )
                                        .pcHoverHighlight()
                                        .clickable { onSelectSort(key) }
                                        .padding(horizontal = 10.dp, vertical = 5.dp),
                                ) {
                                    Text(
                                        text = "${key.label}$arrow",
                                        color = if (selected) colors.accent else colors.textDim,
                                        style = type.caption.copy(fontWeight = FontWeight.Medium),
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(10.dp))

                        if (shown.isEmpty()) {
                            Text(
                                text = "No matching processes.",
                                color = colors.textFaint,
                                style = type.caption,
                            )
                        } else if (!LocalPcWindowInfo.current.isCompact) {
                            // Crisp sortable desktop process table
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(colors.surfaceRaised)
                                    .padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(
                                    text = "Process" + if (state.sortKey == ProcessSortKey.NAME) (if (state.sortDescending) " ▾" else " ▴") else "",
                                    color = if (state.sortKey == ProcessSortKey.NAME) colors.accent else colors.textDim,
                                    style = type.caption.copy(fontWeight = FontWeight.Medium),
                                    modifier = Modifier
                                        .weight(1.4f)
                                        .pcPointerHand()
                                        .clickable { onSelectSort(ProcessSortKey.NAME) },
                                )
                                Text(
                                    text = "PID" + if (state.sortKey == ProcessSortKey.PID) (if (state.sortDescending) " ▾" else " ▴") else "",
                                    color = if (state.sortKey == ProcessSortKey.PID) colors.accent else colors.textDim,
                                    style = type.caption.tabular().copy(fontWeight = FontWeight.Medium),
                                    textAlign = TextAlign.End,
                                    modifier = Modifier
                                        .width(64.dp)
                                        .pcPointerHand()
                                        .clickable { onSelectSort(ProcessSortKey.PID) },
                                )
                                Text(
                                    text = "User" + if (state.sortKey == ProcessSortKey.USER) (if (state.sortDescending) " ▾" else " ▴") else "",
                                    color = if (state.sortKey == ProcessSortKey.USER) colors.accent else colors.textDim,
                                    style = type.caption.copy(fontWeight = FontWeight.Medium),
                                    modifier = Modifier
                                        .width(84.dp)
                                        .pcPointerHand()
                                        .clickable { onSelectSort(ProcessSortKey.USER) },
                                )
                                Text(
                                    text = "Thr" + if (state.sortKey == ProcessSortKey.THREADS) (if (state.sortDescending) " ▾" else " ▴") else "",
                                    color = if (state.sortKey == ProcessSortKey.THREADS) colors.accent else colors.textDim,
                                    style = type.caption.tabular().copy(fontWeight = FontWeight.Medium),
                                    textAlign = TextAlign.End,
                                    modifier = Modifier
                                        .width(42.dp)
                                        .pcPointerHand()
                                        .clickable { onSelectSort(ProcessSortKey.THREADS) },
                                )
                                Text(
                                    text = "CPU" + if (state.sortKey == ProcessSortKey.CPU) (if (state.sortDescending) " ▾" else " ▴") else "",
                                    color = if (state.sortKey == ProcessSortKey.CPU) colors.accent else colors.textDim,
                                    style = type.caption.tabular().copy(fontWeight = FontWeight.Medium),
                                    textAlign = TextAlign.End,
                                    modifier = Modifier
                                        .width(64.dp)
                                        .pcPointerHand()
                                        .clickable { onSelectSort(ProcessSortKey.CPU) },
                                )
                                Text(
                                    text = "Memory" + if (state.sortKey == ProcessSortKey.RSS) (if (state.sortDescending) " ▾" else " ▴") else "",
                                    color = if (state.sortKey == ProcessSortKey.RSS) colors.accent else colors.textDim,
                                    style = type.caption.tabular().copy(fontWeight = FontWeight.Medium),
                                    textAlign = TextAlign.End,
                                    modifier = Modifier
                                        .width(76.dp)
                                        .pcPointerHand()
                                        .clickable { onSelectSort(ProcessSortKey.RSS) },
                                )
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            shown.forEachIndexed { idx, proc ->
                                if (idx > 0) {
                                    HorizontalDivider(thickness = 0.5.dp, color = colors.hairline)
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(6.dp))
                                        .pcHoverHighlight(handCursor = false)
                                        .padding(horizontal = 10.dp, vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Column(
                                        modifier = Modifier.weight(1.4f),
                                        verticalArrangement = Arrangement.spacedBy(1.dp),
                                    ) {
                                        Text(
                                            text = proc.name,
                                            color = colors.text,
                                            style = type.body.copy(fontWeight = FontWeight.Medium),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (proc.cmd.isNotBlank()) {
                                            Text(
                                                text = proc.cmd.take(120),
                                                color = colors.textFaint,
                                                style = MonoTextStyle.copy(
                                                    fontSize = type.micro.fontSize,
                                                    lineHeight = type.micro.lineHeight,
                                                ),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    Text(
                                        text = proc.pid.toString(),
                                        color = colors.textFaint,
                                        style = MonoTextStyle.copy(fontSize = type.caption.fontSize),
                                        textAlign = TextAlign.End,
                                        modifier = Modifier.width(64.dp),
                                    )
                                    Text(
                                        text = proc.user.ifBlank { "–" },
                                        color = colors.textDim,
                                        style = type.caption,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.width(84.dp),
                                    )
                                    Text(
                                        text = proc.thr?.toString() ?: "–",
                                        color = colors.textFaint,
                                        style = type.caption.tabular(),
                                        textAlign = TextAlign.End,
                                        modifier = Modifier.width(42.dp),
                                    )
                                    Text(
                                        text = String.format(Locale.US, "%.1f%%", proc.cpu),
                                        color = if (proc.cpu > 50.0) colors.bad else colors.text,
                                        style = type.caption.tabular().copy(fontWeight = FontWeight.Medium),
                                        textAlign = TextAlign.End,
                                        modifier = Modifier.width(64.dp),
                                    )
                                    Text(
                                        text = PcFormatters.formatBytes(proc.rss, digits = 0),
                                        color = colors.textDim,
                                        style = type.caption.tabular(),
                                        textAlign = TextAlign.End,
                                        modifier = Modifier.width(76.dp),
                                    )
                                }
                            }
                            if (filteredCount > shown.size) {
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(
                                    text = "Showing ${shown.size} of $filteredCount",
                                    color = colors.textFaint,
                                    style = type.caption.tabular(),
                                )
                            }
                        } else {
                            shown.forEachIndexed { idx, proc ->
                                if (idx > 0) {
                                    HorizontalDivider(
                                        thickness = 0.5.dp,
                                        color = colors.hairline,
                                        modifier = Modifier.padding(vertical = 8.dp),
                                    )
                                }
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Text(
                                            text = proc.name,
                                            color = colors.text,
                                            style = type.body.copy(fontWeight = FontWeight.SemiBold),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Text(
                                            text = String.format(Locale.US, "%.1f%%", proc.cpu),
                                            color = if (proc.cpu > 50.0) colors.bad else colors.text,
                                            style = type.caption.tabular().copy(fontWeight = FontWeight.Medium),
                                            textAlign = TextAlign.End,
                                            modifier = Modifier.width(56.dp),
                                        )
                                        Text(
                                            text = PcFormatters.formatBytes(proc.rss, digits = 0),
                                            color = colors.textDim,
                                            style = type.caption.tabular(),
                                            textAlign = TextAlign.End,
                                            modifier = Modifier.width(64.dp),
                                        )
                                    }
                                    val meta = buildString {
                                        append("PID ${proc.pid} · ${proc.user.ifBlank { "–" }} · ${proc.thr?.toString() ?: "–"} thr")
                                        if (proc.gpu != null) {
                                            append(" · GPU ${proc.gpu.roundToInt()} MB")
                                        }
                                    }
                                    Text(
                                        text = meta,
                                        color = colors.textFaint,
                                        style = type.micro.tabular(),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (proc.cmd.isNotBlank()) {
                                        Text(
                                            text = proc.cmd.take(120),
                                            color = colors.textFaint,
                                            style = MonoTextStyle.copy(
                                                fontSize = type.micro.fontSize,
                                                lineHeight = type.micro.lineHeight,
                                            ),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                            if (filteredCount > shown.size) {
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(
                                    text = "Showing ${shown.size} of $filteredCount",
                                    color = colors.textFaint,
                                    style = type.caption.tabular(),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
