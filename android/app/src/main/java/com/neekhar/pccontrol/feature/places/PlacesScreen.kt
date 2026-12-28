package com.neekhar.pccontrol.feature.places

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.staggeredgrid.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.WbSunny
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
    val prefs = remember(context) { context.getSharedPreferences("places", android.content.Context.MODE_PRIVATE) }
    var dark by remember { mutableStateOf(prefs.getBoolean("dark", false)) }
    PaperTheme(dark) {
        Board(state, viewModel, onBack, pick, dark) {
            dark = !dark
            prefs.edit().putBoolean("dark", dark).apply()
        }
        val editor = state.editor
        val selected = state.selected
        when {
            editor != null -> EditorSheet(editor, state, viewModel)
            selected != null -> key(selected.id) { DetailSheet(selected, state, viewModel) { pick(selected) } }
        }
    }
}

@Composable
private fun Board(
    state: PlacesState,
    vm: PlacesViewModel,
    back: () -> Unit,
    pick: (Place) -> Unit,
    dark: Boolean,
    toggleDark: () -> Unit,
) {
    var canvas by rememberSaveable { mutableStateOf(true) }
    val all = remember(state.places, state.moves) { state.positionedPlaces() }
    val matching = remember(all, state.filters) { all.filter { it.matches(state.filters) } }
    val visible = remember(matching, state.filters.status) {
        matching.filter { state.filters.status == null || it.status == state.filters.status }
    }
    val menu = remember(state.dishes, state.filters, state.shuffleOrder) {
        state.dishes.menu(state.filters, state.shuffleOrder)
    }
    val error = state.error ?: state.loadError
    val empty = if (state.orderAgain) menu.isEmpty() else visible.isEmpty()
    Box(Modifier.fillMaxSize().paperGrain().safeDrawingPadding()) {
        Column(Modifier.fillMaxSize()) {
            Masthead(state, vm, back, matching, canvas, dark, toggleDark)
            if (error != null) {
                Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(error, Modifier.weight(1f), color = Tomato, maxLines = 2)
                    PaperButton("Retry", vm::retry)
                }
            }
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.TopCenter) {
                if (canvas && !state.orderAgain) {
                    PlacesCanvas(all, visible, state.filters, vm, state.busy, pick) { canvas = false }
                } else {
                    DottedPaper()
                    key(state.orderAgain, state.filters) { PlaceGrid(visible, menu, state, vm, pick) }
                    if (!state.orderAgain) {
                        ViewPill(false, Modifier.align(Alignment.BottomEnd).padding(12.dp)) { canvas = true }
                    }
                }
                if (empty && !state.loading && error == null) {
                    Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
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
private fun PlaceGrid(
    visible: List<Place>,
    menu: List<OrderAgainItem>,
    state: PlacesState,
    vm: PlacesViewModel,
    pick: (Place) -> Unit,
) {
    val full = StaggeredGridItemSpan.FullLine
    val places = remember(visible, state.grouped) { visible.sections(state.grouped) { it.area } }
    val dishes = remember(menu, state.grouped) { menu.sections(state.grouped) { it.area } }
    LazyVerticalStaggeredGrid(
        columns = StaggeredGridCells.Adaptive(156.dp),
        modifier = Modifier.widthIn(max = 1000.dp).fillMaxSize(),
        contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 80.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalItemSpacing = 16.dp,
    ) {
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
private fun Masthead(
    state: PlacesState,
    vm: PlacesViewModel,
    back: () -> Unit,
    matching: List<Place>,
    canvas: Boolean,
    dark: Boolean,
    toggleDark: () -> Unit,
) {
    val f = state.filters
    val wanted = matching.count { it.status == PlaceStatus.Wanted }
    Column(Modifier.fillMaxWidth().padding(top = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") }
            Column(Modifier.weight(1f)) {
                Text(buildAnnotatedString {
                    withStyle(SpanStyle(color = Forest)) { append("Ayush") }
                    append(" & ")
                    withStyle(SpanStyle(color = Clay)) { append("Amrita") }
                }, style = Hand, fontSize = 16.sp)
                Text("Table for Two", style = Heading, fontSize = 27.sp, lineHeight = 31.sp, letterSpacing = (-1).sp)
                if (state.meta != null && !state.orderAgain) Text("$wanted to try · ${matching.size - wanted} visited",
                    style = Typewriter, color = Sepia, maxLines = 1)
            }
            IconButton(onClick = toggleDark) {
                Icon(if (dark) Icons.Rounded.WbSunny else Icons.Rounded.DarkMode,
                    if (dark) "Use light paper" else "Use dark paper", tint = if (dark) Mustard else Ink)
            }
            IconButton(onClick = vm::refresh, enabled = !state.busy) { Icon(Icons.Rounded.Refresh, "Refresh") }
        }
        Box(Modifier.fillMaxWidth()) {
            HorizontalDivider(Modifier.align(Alignment.BottomCenter), color = Rule)
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                BoardTab.entries.forEach { tab ->
                    val active = if (state.orderAgain) tab == BoardTab.Again else tab != BoardTab.Again && tab.status == f.status
                    val weight = when (tab) {
                        BoardTab.Wanted -> 1.2f
                        BoardTab.Visited -> 1f
                        BoardTab.All -> .65f
                        BoardTab.Again -> 1.35f
                    }
                    Box(Modifier.weight(weight).fillMaxHeight().heightIn(min = 44.dp)
                        .semantics { selected = active }.clickable(role = Role.Tab) {
                            if (!active) vm.switchTab(tab)
                        }, contentAlignment = Alignment.Center) {
                        Text(tab.label, Modifier.padding(vertical = 12.dp), style = Small, fontWeight = FontWeight.Bold,
                            color = if (active) Tomato else Ink)
                        if (active) HorizontalDivider(Modifier.align(Alignment.BottomCenter), thickness = 3.dp, color = Tomato)
                    }
                }
            }
        }
        Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PaperField(f.query, { vm.filter(f.copy(query = it)) }, Modifier.weight(1f),
                if (state.orderAgain) "Search dishes, places or notes" else "Search places, dishes or notes")
            PaperButton("+ Add", { vm.add() }, fill = Ink, color = Paper, enabled = !state.busy)
        }
        LazyRow(Modifier.fillMaxWidth().padding(bottom = 8.dp),
            contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(null to "Both", "ayush" to "Ayush", "amrita" to "Amrita").forEach { (id, name) ->
                item {
                    val active = f.addedBy == id
                    val ink = if (id == null) Ink else inkFor(id)
                    PaperButton(name, { vm.filter(f.copy(addedBy = if (active) null else id)) },
                        fill = if (active) ink else CardPaper, color = if (active) CardPaper else ink, style = Hand)
                }
            }
            if (!state.orderAgain) {
                item {
                    ChoiceMenu("Category", f.category, state.meta?.categories.orEmpty().map { it.id to it.label }) {
                        vm.filter(f.copy(category = it))
                    }
                }
                item {
                    ChoiceMenu("Area", f.area, state.meta?.areas.orEmpty().map { it to it }) {
                        vm.filter(f.copy(area = it))
                    }
                }
                if (!canvas) item {
                    ChoiceMenu("Sort", f.sort, listOf("recent" to "Newest", "rating" to "Top rated",
                        "visited" to "Last visited", "name" to "A–Z"), allowAll = false) {
                        vm.filter(f.copy(sort = it ?: "recent"))
                    }
                }
            }
            if (!canvas || state.orderAgain) item {
                PaperButton("Neighbourhood", vm::group, fill = if (state.grouped) Ink else Kraft,
                    color = if (state.grouped) Paper else Ink)
            }
        }
    }
}
