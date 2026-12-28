package com.neekhar.pccontrol.feature.places

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import com.neekhar.pccontrol.core.theme.PcDimens
import com.neekhar.pccontrol.core.theme.PcTheme
import com.neekhar.pccontrol.core.ui.PcButton
import com.neekhar.pccontrol.core.ui.PcButtonVariant
import com.neekhar.pccontrol.core.ui.PcCard
import com.neekhar.pccontrol.core.ui.PcCompactTextField
import com.neekhar.pccontrol.core.ui.PcErrorBanner
import com.neekhar.pccontrol.core.ui.PcFilterChip
import com.neekhar.pccontrol.core.ui.PcIconButton
import com.neekhar.pccontrol.core.ui.PcScaffold
import com.neekhar.pccontrol.core.ui.PcSegmentedControl
import com.neekhar.pccontrol.core.ui.PcTone

@Composable
fun PlacesScreen(viewModel: PlacesViewModel, onBack: () -> Unit) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val list = rememberLazyListState()
    val counts = state.meta?.counts
    LifecycleResumeEffect(viewModel) {
        viewModel.refresh()
        onPauseOrDispose { }
    }
    PcScaffold(
        title = "Places",
        statusText = when {
            state.loadError != null -> "Couldn’t refresh"
            counts == null -> "Loading logbook…"
            else -> "${counts.wantToGo} to try · ${counts.visited} visited"
        },
        statusTone = if (state.loadError != null) PcTone.Warn else PcTone.Faint,
        showStatusDot = true,
        onBack = onBack,
        listState = list,
        actions = {
            PcIconButton(Icons.Rounded.Refresh, "Refresh places", viewModel::refresh, enabled = !state.busy)
            PcButton("Add", { viewModel.add() }, icon = Icons.Rounded.Add, compact = true, enabled = !state.busy)
        },
    ) { padding ->
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            LazyColumn(
                state = list,
                modifier = Modifier.widthIn(max = 720.dp).fillMaxSize(),
                contentPadding = PaddingValues(
                    start = PcDimens.ScreenPad, end = PcDimens.ScreenPad,
                    top = padding.calculateTopPadding() + 8.dp,
                    bottom = padding.calculateBottomPadding() + 24.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item("filters") { Filters(state.filters, state.meta, viewModel::filter) }
                val error = state.error ?: state.loadError
                if (error != null) {
                    item("error") {
                        PcErrorBanner(
                            title = error, actionLabel = "Refresh",
                            onAction = { viewModel.filter(state.filters) },
                        )
                    }
                }
                if (state.places.isEmpty() && error == null) {
                    item("empty") {
                        PcCard(Modifier.fillMaxWidth()) {
                            Text(
                                when {
                                    state.loading -> "Loading places…"
                                    counts?.total == 0 -> "Save a Reel, a Maps link or a place you’d like to try."
                                    else -> "No places match these filters."
                                },
                                style = PcTheme.type.body, color = PcTheme.colors.textDim,
                            )
                            if (!state.loading && counts?.total != 0) {
                                PcButton("Show all places", { viewModel.filter(PlacesFilters(status = null)) },
                                    variant = PcButtonVariant.Ghost)
                            }
                        }
                    }
                }
                items(state.places, key = { it.id }) { place ->
                    PcCard(Modifier.fillMaxWidth(), onClick = { viewModel.open(place) }) {
                        PlaceHeading(place, viewModel)
                        Ratings(place, viewModel, state.busy)
                        if (place.items.isNotEmpty()) {
                            Row(
                                Modifier.padding(bottom = 8.dp).horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                place.items.take(3).forEach { dish ->
                                    Badge(listOfNotNull(dish.name, dish.verdict?.label).joinToString(" · "))
                                }
                                if (place.items.size > 3) Badge("+${place.items.size - 3}")
                            }
                        }
                        PlaceActions(place, viewModel, state.busy)
                    }
                }
            }
        }
    }

    val editor = state.editor
    val selected = state.selected
    when {
        editor != null -> EditorSheet(editor, state, viewModel)
        selected != null -> DetailSheet(selected, state, viewModel)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Filters(filters: PlacesFilters, meta: PlacesMeta?, change: (PlacesFilters) -> Unit) {
    val statuses = listOf(PlaceStatus.Wanted, PlaceStatus.Visited, null)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PcSegmentedControl(
            options = statuses.map { it?.label ?: "All" },
            selectedIndex = statuses.indexOf(filters.status),
            onSelect = { change(filters.copy(status = statuses[it])) },
        )
        PcCompactTextField(
            filters.query, { change(filters.copy(query = it)) }, Modifier.fillMaxWidth(),
            placeholder = "Search places, areas, notes or dishes",
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            PcFilterChip("All", filters.addedBy == null, { change(filters.copy(addedBy = null)) })
            meta?.people?.forEach { person ->
                PcFilterChip(person.name, filters.addedBy == person.id, { change(filters.copy(addedBy = person.id)) })
            }
            ChoiceMenu(
                "Category", filters.category, meta?.categories.orEmpty().map { it.id to it.label },
            ) { change(filters.copy(category = it)) }
            ChoiceMenu("Area", filters.area, meta?.areas.orEmpty().map { it to it }) {
                change(filters.copy(area = it))
            }
        }
    }
}

@Composable
internal fun ChoiceMenu(
    label: String,
    value: String?,
    choices: List<Pair<String, String>>,
    allowAll: Boolean = true,
    change: (String?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val selected = choices.firstOrNull { it.first == value }?.second ?: value
    Box {
        PcFilterChip("${selected ?: label} ▾", value != null && allowAll, { expanded = true })
        DropdownMenu(expanded, { expanded = false }, containerColor = PcTheme.colors.surfaceRaised) {
            if (allowAll) {
                DropdownMenuItem(text = { Text("All", style = PcTheme.type.body) }, onClick = {
                    expanded = false
                    change(null)
                })
            }
            choices.forEach { (id, title) ->
                DropdownMenuItem(
                    text = { Text(title, style = PcTheme.type.body) },
                    onClick = {
                        expanded = false
                        change(id)
                    },
                )
            }
        }
    }
}

@Composable
private fun Badge(label: String, color: Color = PcTheme.colors.textDim) {
    Text(
        label, style = PcTheme.type.label, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = Modifier.widthIn(max = 200.dp)
            .background(color.copy(alpha = .12f), RoundedCornerShape(PcDimens.RadiusPill))
            .padding(horizontal = 10.dp, vertical = 4.dp),
    )
}

@Composable
internal fun PlaceHeading(place: Place, viewModel: PlacesViewModel) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    val context = LocalContext.current
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        viewModel.thumbnail(place)?.let { (url, headers) ->
            val request = remember(context, url, headers) {
                ImageRequest.Builder(context).data(url)
                    .httpHeaders(NetworkHeaders.Builder().apply {
                        headers.forEach { (name, value) -> set(name, value) }
                    }.build()).build()
            }
            AsyncImage(
                model = request, contentDescription = null, contentScale = ContentScale.Crop,
                modifier = Modifier.size(76.dp).clip(RoundedCornerShape(PcDimens.RadiusMd)),
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(place.name, style = type.collapsedTitle, color = colors.text)
            Text(listOfNotNull(place.area, place.city, place.categoryLabel).joinToString(" · "), style = type.caption)
            val sage = if (colors.isDark) Color(0xFFB3CBB5) else Color(0xFF406349)
            val rose = if (colors.isDark) Color(0xFFE1B6BE) else Color(0xFF894458)
            Badge("Added by ${place.addedByName}", if (place.addedBy == "amrita") rose else sage)
        }
    }
}

@Composable
internal fun Ratings(place: Place, viewModel: PlacesViewModel, busy: Boolean) {
    val colors = PcTheme.colors
    val amrita = viewModel.amrita
    val mine = place.rating(amrita)
    val partner = place.rating(!amrita)
    val name = if (amrita) "Ayush" else "Amrita"
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(if (amrita) "Amrita" else "Ayush", style = PcTheme.type.label)
        for (stars in 1..5) {
            val description = if (mine == stars) "Your rating is $stars out of 5. Tap to clear" else "Rate $stars out of 5"
            Box(
                Modifier.weight(1f).size(44.dp).clickable(enabled = !busy, role = Role.Button) {
                    viewModel.rate(place, stars)
                },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Rounded.Star, description, Modifier.size(24.dp),
                    tint = if (stars <= (mine ?: 0)) colors.warn else colors.textFaint,
                )
            }
        }
        Text(name, style = PcTheme.type.label)
        Icon(Icons.Rounded.Star, null, Modifier.padding(horizontal = 4.dp).size(16.dp),
            tint = if (partner == null) colors.textFaint else colors.warn)
        Text(partner?.toString() ?: "–", style = PcTheme.type.chip, color = colors.text)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlaceActions(place: Place, viewModel: PlacesViewModel, busy: Boolean) {
    val context = LocalContext.current
    fun open(url: String) {
        val uri = Uri.parse(url)
        if (uri.scheme?.lowercase() !in setOf("https", "http")) return
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, uri)) }.onFailure {
            Toast.makeText(context, "Couldn’t open link", Toast.LENGTH_SHORT).show()
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        PcButton(
            if (place.status == PlaceStatus.Visited) "Want to go" else "Mark visited",
            { viewModel.toggle(place) }, variant = PcButtonVariant.Subtle, compact = true, enabled = !busy,
        )
        PcButton("Maps", { open(place.mapsLink()) }, variant = PcButtonVariant.Subtle, compact = true)
        place.instagramUrl?.let { url ->
            PcButton("Watch Reel", { open(url) }, variant = PcButtonVariant.Subtle, compact = true)
        }
    }
}
