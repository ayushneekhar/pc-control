package com.neekhar.pccontrol.feature.places

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.staggeredgrid.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
fun PlacesScreen(viewModel: PlacesViewModel, onBack: () -> Unit) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current.applicationContext
    var target by rememberSaveable { mutableStateOf<Long?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_PHOTOS)) { uris ->
        target?.let { viewModel.upload(context, it, uris) }
        target = null
    }
    val pick: (Place) -> Unit = { place ->
        target = place.id
        if (state.selected == null) viewModel.open(place.id, place)
        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    }
    LifecycleResumeEffect(viewModel) {
        viewModel.refresh()
        onPauseOrDispose { }
    }
    PaperTheme {
        Board(state, viewModel, onBack, pick)
        val editor = state.editor
        val selected = state.selected
        when {
            editor != null -> EditorSheet(editor, state, viewModel)
            selected != null -> key(selected.id) { DetailSheet(selected, state, viewModel) { pick(selected) } }
        }
    }
}

@Composable
private fun Board(state: PlacesState, vm: PlacesViewModel, back: () -> Unit, pick: (Place) -> Unit) {
    val menu = remember(state.dishes, state.filters, state.shuffleOrder) {
        state.dishes.menu(state.filters, state.shuffleOrder)
    }
    val places = remember(state.places, state.grouped) { state.places.sections(state.grouped) { it.area } }
    val dishes = remember(menu, state.grouped) { menu.sections(state.grouped) { it.area } }
    val error = state.error ?: state.loadError
    val full = StaggeredGridItemSpan.FullLine
    Box(Modifier.fillMaxSize().paperGrain().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
        LazyVerticalStaggeredGrid(
            columns = StaggeredGridCells.Adaptive(156.dp),
            modifier = Modifier.widthIn(max = 1000.dp).fillMaxSize(),
            contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 44.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalItemSpacing = 16.dp,
        ) {
            item(key = "header", span = full) { Masthead(state, vm, back) }
            if (error != null) {
                item(key = "error", span = full) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(error, Modifier.weight(1f), color = Tomato)
                        PaperButton("Retry", vm::retry)
                    }
                }
            }
            if (state.orderAgain) {
                item(key = "shuffle", span = full) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("What should we eat?", Modifier.weight(1f), style = Heading)
                            PaperButton("Shuffle", vm::shuffle, fill = Tomato, color = CardPaper, enabled = menu.size > 1)
                        }
                        if (state.shuffleOrder.isNotEmpty() && menu.isNotEmpty()) {
                            val pickDish = menu.first()
                            Text("How about the ${pickDish.name} at ${pickDish.placeName}?",
                                style = Hand, color = inkFor(pickDish.lovedBy))
                        }
                    }
                }
                dishes.forEach { (area, rows) ->
                    if (area != null) item(span = full) { Section(area, rows.size) }
                    items(rows, key = { it.key }) { dish ->
                        DishCard(dish, vm, state.shuffleOrder.isNotEmpty() && dish == menu.first())
                    }
                }
            } else {
                places.forEach { (area, rows) ->
                    if (area != null) item(span = full) { Section(area, rows.size) }
                    items(rows, key = { it.id }) { place ->
                        if (place.status == PlaceStatus.Wanted) Ticket(place, vm, state.busy)
                        else Polaroid(place, vm, state.busy) { pick(place) }
                    }
                }
            }
            if (!state.loading && error == null && (if (state.orderAgain) menu.isEmpty() else state.places.isEmpty())) {
                item(span = full) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(when {
                            state.orderAgain && state.dishes.isEmpty() -> "Mark a dish ♥ LOVED on a receipt to save it here."
                            state.filters.query.isNotBlank() || state.filters.addedBy != null ||
                                state.filters.category != null || state.filters.area != null -> "No matches for these filters."
                            state.filters.status == PlaceStatus.Visited -> "Tap “We went!” on a ticket to make your first print."
                            else -> "Save a Reel, a Maps link or a place you’d like to try."
                        }, style = Hand, color = Sepia)
                        PaperButton("Clear filters", { vm.filter(PlacesFilters(status = state.filters.status)) })
                    }
                }
            }
        }
        if (state.loading || state.busy || state.opening) {
            LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp), color = Tomato, trackColor = Kraft)
        }
    }
}

@Composable
private fun Section(area: String, count: Int) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("$area · $count", style = Hand, color = Sepia)
        HorizontalDivider(Modifier.weight(1f), color = Rule)
    }
}

@Composable
private fun Masthead(state: PlacesState, vm: PlacesViewModel, back: () -> Unit) {
    val counts = state.meta?.counts
    val f = state.filters
    var link by rememberSaveable { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") }
            Column(Modifier.weight(1f)) {
                Text(buildAnnotatedString {
                    withStyle(SpanStyle(color = Forest)) { append("Ayush") }
                    append(" & ")
                    withStyle(SpanStyle(color = Clay)) { append("Amrita") }
                }, style = Hand, fontSize = 18.sp)
                Text("Table for Two", style = Heading, fontSize = 33.sp, lineHeight = 38.sp, letterSpacing = (-1).sp)
                if (counts != null) Text("${counts.wantToGo} to try · ${counts.visited} visited",
                    style = Typewriter, color = Sepia)
            }
            IconButton(onClick = vm::refresh, enabled = !state.busy) { Icon(Icons.Rounded.Refresh, "Refresh") }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PaperField(link, { link = it }, Modifier.weight(1f), "Paste a Reel, Maps link or name")
            PaperButton("+ Add", { vm.add(link); link = "" }, fill = Ink, color = Paper, enabled = !state.busy)
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
            BoardTab.entries.forEach { tab ->
                val active = if (state.orderAgain) tab == BoardTab.Again else tab != BoardTab.Again && tab.status == f.status
                Column(Modifier.semantics { selected = active }.clickable(role = Role.Tab) {
                    if (!active) vm.switchTab(tab)
                }.width(IntrinsicSize.Max)) {
                    Text(tab.label, Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
                        style = Small, fontWeight = FontWeight.Bold,
                        color = if (active || tab == BoardTab.Again) Tomato else Ink)
                    HorizontalDivider(thickness = if (active) 3.dp else 1.dp, color = if (active) Tomato else Rule)
                }
            }
        }
        PaperField(f.query, { vm.filter(f.copy(query = it)) }, Modifier.fillMaxWidth(),
            if (state.orderAgain) "Search dishes, places or notes" else "Search places, dishes, notes or captions")
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(null to "Both", "ayush" to "Ayush", "amrita" to "Amrita").forEach { (id, name) ->
                val active = f.addedBy == id
                val ink = id?.let(::inkFor) ?: Ink
                PaperButton(name, { vm.filter(f.copy(addedBy = if (active) null else id)) },
                    fill = if (active) ink else CardPaper, color = if (active) CardPaper else ink, style = Hand)
            }
            PaperButton("Neighbourhood", vm::group, fill = if (state.grouped) Ink else Kraft,
                color = if (state.grouped) Paper else Ink)
            if (!state.orderAgain) {
                ChoiceMenu("Category", f.category, state.meta?.categories.orEmpty().map { it.id to it.label }) {
                    vm.filter(f.copy(category = it))
                }
                ChoiceMenu("Area", f.area, state.meta?.areas.orEmpty().map { it to it }) {
                    vm.filter(f.copy(area = it))
                }
                ChoiceMenu("Sort", f.sort, listOf("recent" to "Newest", "rating" to "Top rated",
                    "visited" to "Last visited", "name" to "A–Z"), allowAll = false) {
                    vm.filter(f.copy(sort = it ?: "recent"))
                }
            }
        }
    }
}
