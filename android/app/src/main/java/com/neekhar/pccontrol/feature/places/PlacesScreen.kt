package com.neekhar.pccontrol.feature.places

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.staggeredgrid.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** The shared scrapbook: the Places board and its Movies sibling, one tap apart. */
@Composable
fun PlacesScreen(viewModel: PlacesViewModel, movies: MoviesViewModel, onBack: () -> Unit) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val movieState by movies.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current.applicationContext
    val prefs = remember(context) { context.getSharedPreferences("places", Context.MODE_PRIVATE) }
    var dark by remember { mutableStateOf(prefs.getBoolean("dark", false)) }
    var showMovies by remember { mutableStateOf(prefs.getBoolean("movies", false)) }
    var canvas by rememberSaveable { mutableStateOf(true) }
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
    // Sharing a link to the app opens the place editor, whichever board was open last.
    val sharing = state.editor != null
    LaunchedEffect(sharing) { if (sharing) showMovies = false }
    LifecycleResumeEffect(viewModel, movies, showMovies) {
        if (showMovies) movies.refresh() else viewModel.refresh()
        onPauseOrDispose { }
    }
    val chrome = ScrapbookChrome(
        movies = showMovies,
        switchBoard = {
            showMovies = it
            prefs.edit().putBoolean("movies", it).apply()
        },
        canvas = canvas,
        showCanvas = { canvas = it },
        dark = dark,
        toggleDark = {
            dark = !dark
            prefs.edit().putBoolean("dark", dark).apply()
        },
        back = onBack,
    )
    PaperTheme(dark) {
        if (showMovies) {
            MoviesBoard(movieState, movies, chrome)
            val editor = movieState.editor
            val selected = movieState.selected
            val tonight = movieState.tonight
            when {
                editor != null -> MovieEditorSheet(editor, movieState, movies)
                selected != null -> key(selected.id) { MovieDetailSheet(selected, movieState, movies) }
                tonight != null -> TonightTicket(tonight, movieState.movies.tonightPool(movieState.filters).size, movies)
            }
        } else {
            PlacesBoard(state, viewModel, chrome, pick)
            val editor = state.editor
            val selected = state.selected
            when {
                editor != null -> EditorSheet(editor, state, viewModel)
                selected != null -> key(selected.id) { DetailSheet(selected, state, viewModel) { pick(selected) } }
            }
        }
    }
}

@Composable
private fun PlacesBoard(state: PlacesState, vm: PlacesViewModel, chrome: ScrapbookChrome, pick: (Place) -> Unit) {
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
    ScrapbookPage(state.loading || state.busy || state.opening, error, vm::retry, { PlacesMasthead(state, vm, matching, chrome) }) {
        if (chrome.canvas && !state.orderAgain) {
            BoardCanvas(all, visible, state.filters, vm::move, { chrome.showCanvas(false) }) { place, viewport, lifted ->
                if (place.status == PlaceStatus.Wanted) Ticket(place, vm, state.busy, viewport, lifted)
                else Polaroid(place, vm, state.busy, viewport, lifted) { pick(place) }
            }
        } else {
            DottedPaper()
            key(state.orderAgain, state.filters) { PlaceGrid(visible, menu, state, vm, pick) }
            if (!state.orderAgain) {
                ViewPill(false, Modifier.align(Alignment.BottomEnd).padding(12.dp)) { chrome.showCanvas(true) }
            }
        }
        if (empty && !state.loading && error == null) {
            EmptyBoard(when {
                state.orderAgain && state.dishes.isEmpty() -> "Mark a dish ♥ LOVED on a receipt to save it here."
                state.filters.query.isNotBlank() || state.filters.addedBy != null ||
                    state.filters.category != null || state.filters.area != null -> "No matches for these filters."
                state.filters.status == PlaceStatus.Visited -> "Tap “We went!” on a ticket to make your first print."
                else -> "Save a Reel, a Maps link or a place you’d like to try."
            }) { vm.filter(PlacesFilters(status = state.filters.status)) }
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
                            style = handStyleFor(pickDish.lovedBy), color = inkFor(pickDish.lovedBy))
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
private fun PlacesMasthead(state: PlacesState, vm: PlacesViewModel, matching: List<Place>, chrome: ScrapbookChrome) {
    val f = state.filters
    val wanted = matching.count { it.status == PlaceStatus.Wanted }
    val counted = state.meta != null && !state.orderAgain
    Column(Modifier.fillMaxWidth().padding(top = 6.dp)) {
        MastheadTitle(chrome, "Table for Two", if (counted) "$wanted to try · ${matching.size - wanted} visited" else null,
            !state.busy, vm::refresh)
        InkTabs(BoardTab.entries.map { tab ->
            val active = if (state.orderAgain) tab == BoardTab.Again else tab != BoardTab.Again && tab.status == f.status
            val weight = when (tab) {
                BoardTab.Wanted -> 1.2f
                BoardTab.Visited -> 1f
                BoardTab.All -> .65f
                BoardTab.Again -> 1.35f
            }
            InkTab(tab.label, weight, active) { vm.switchTab(tab) }
        })
        SearchRow(f.query, if (state.orderAgain) "Search dishes, places or notes" else "Search places, dishes or notes",
            !state.busy, { vm.filter(f.copy(query = it)) }) { vm.add() }
        FilterRow {
            people(f.addedBy) { vm.filter(f.copy(addedBy = it)) }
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
                if (!chrome.canvas) item {
                    ChoiceMenu("Sort", f.sort, listOf("recent" to "Newest", "rating" to "Top rated",
                        "visited" to "Last visited", "name" to "A–Z"), allowAll = false) {
                        vm.filter(f.copy(sort = it ?: "recent"))
                    }
                }
            }
            if (!chrome.canvas || state.orderAgain) item { TogglePill("Neighbourhood", state.grouped, vm::group) }
        }
    }
}
