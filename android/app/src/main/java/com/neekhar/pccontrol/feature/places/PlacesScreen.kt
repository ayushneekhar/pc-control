package com.neekhar.pccontrol.feature.places

import android.content.Context
import androidx.activity.compose.BackHandler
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
import kotlinx.coroutines.delay

/**
 * The shared scrapbook: Places, Movies, Activities and Trips, a page turn apart. [initialBoard] and [initialItem] come from
 * Home or a deep link; without them the last open chapter returns.
 */
@Composable
fun PlacesScreen(
    viewModel: PlacesViewModel,
    movies: MoviesViewModel,
    activities: ActivitiesViewModel,
    trips: TripsViewModel,
    onBack: () -> Unit,
    initialBoard: String? = null,
    initialItem: Long? = null,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val movieState by movies.uiState.collectAsStateWithLifecycle()
    val activityState by activities.uiState.collectAsStateWithLifecycle()
    val tripState by trips.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current.applicationContext
    val prefs = remember(context) { context.getSharedPreferences("places", Context.MODE_PRIVATE) }
    var dark by remember { mutableStateOf(prefs.getBoolean("dark", false)) }
    var board by rememberSaveable(initialBoard, initialItem) {
        mutableStateOf(ScrapbookBoard.of(initialBoard)
            ?: ScrapbookBoard.saved(prefs.getString("board", null), prefs.getBoolean("movies", false)))
    }
    var searching by rememberSaveable { mutableStateOf(false) }
    var canvas by rememberSaveable { mutableStateOf(true) }
    var target by rememberSaveable { mutableStateOf<Long?>(null) }

    // Rebuilt only when the open chapter's filters change, so loading, busy or list updates leave the bar alone.
    val heading = when (board) {
        ScrapbookBoard.PLACES -> remember(viewModel, state.filters, state.orderAgain) {
            ChapterHeading("Table for Two", state.filters.query,
                if (state.orderAgain) "Dishes, places or notes" else "Places, dishes or notes") {
                viewModel.filter(state.filters.copy(query = it))
            }
        }
        ScrapbookBoard.MOVIES -> remember(movies, movieState.filters) {
            ChapterHeading("Seats for Two", movieState.filters.query,
                "Titles, people, quotes or notes") { movies.filter(movieState.filters.copy(query = it)) }
        }
        ScrapbookBoard.ACTIVITIES -> remember(activities, activityState.filters) {
            ChapterHeading("Little Adventures", activityState.filters.query,
                "Ideas, places or notes") { activities.filter(activityState.filters.copy(query = it)) }
        }
        ScrapbookBoard.TRIPS -> remember(trips, tripState.filters) {
            ChapterHeading("Away Together", tripState.filters.query,
                "Trips, tickets or notes") { trips.filter(tripState.filters.copy(query = it)) }
        }
    }
    fun closeSearch() {
        searching = false
        heading.search("")
    }
    fun show(next: ScrapbookBoard) {
        if (next == board) return
        if (searching) closeSearch()
        board = next
        prefs.edit().putString("board", next.id).apply()
    }
    fun refresh(which: ScrapbookBoard) = when (which) {
        ScrapbookBoard.PLACES -> viewModel.refresh()
        ScrapbookBoard.MOVIES -> movies.refresh()
        ScrapbookBoard.ACTIVITIES -> activities.refresh()
        ScrapbookBoard.TRIPS -> trips.refresh()
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_PHOTOS)) { uris ->
        target?.let {
            when (board) {
                ScrapbookBoard.ACTIVITIES -> activities.upload(context, it, uris)
                ScrapbookBoard.TRIPS -> trips.upload(context, it, uris)
                else -> viewModel.upload(context, it, uris)
            }
        }
        target = null
    }
    val pick: (Long) -> Unit = { id ->
        target = id
        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    }
    // Sharing a link to the app opens the place editor, whichever chapter was open last.
    val sharing = state.editor != null
    LaunchedEffect(sharing) { if (sharing) show(ScrapbookBoard.PLACES) }
    LifecycleResumeEffect(viewModel, movies, activities, trips, board) {
        refresh(board)
        onPauseOrDispose { }
    }
    // Fetch the other chapters too, so that turning to one shows it filled in.
    LaunchedEffect(viewModel, movies, activities, trips) {
        delay(600)
        if (!viewModel.uiState.value.loaded && board != ScrapbookBoard.PLACES) viewModel.refresh()
        if (!movies.uiState.value.loaded && board != ScrapbookBoard.MOVIES) movies.refresh()
        if (!activities.uiState.value.loaded && board != ScrapbookBoard.ACTIVITIES) activities.refresh()
        if (!trips.uiState.value.loaded && board != ScrapbookBoard.TRIPS) trips.refresh()
    }
    var opened by rememberSaveable(initialBoard, initialItem) { mutableStateOf(initialItem == null) }
    LaunchedEffect(opened) {
        if (opened || initialItem == null) return@LaunchedEffect
        opened = true
        when (board) {
            ScrapbookBoard.PLACES -> viewModel.open(initialItem)
            ScrapbookBoard.MOVIES -> movies.open(initialItem)
            ScrapbookBoard.ACTIVITIES -> activities.open(initialItem)
            ScrapbookBoard.TRIPS -> trips.open(initialItem)
        }
    }
    BackHandler(searching) { closeSearch() }

    // A new chrome per recomposition would stop every board from skipping.
    val chrome = remember(canvas) { ScrapbookChrome(canvas) { canvas = it } }
    PaperTheme(dark) {
        Column(Modifier.fillMaxSize().paperGrain()) {
            ScrapbookBar(board, ::show, heading, onBack, searching, { if (it) searching = true else closeSearch() },
                { refresh(board) }, dark, {
                    dark = !dark
                    prefs.edit().putBoolean("dark", dark).apply()
                })
            PageTurn(board, Modifier.fillMaxWidth().weight(1f)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))) { page ->
                when (page) {
                    ScrapbookBoard.PLACES -> PlacesBoard(state, viewModel, chrome)
                    ScrapbookBoard.MOVIES -> MoviesBoard(movieState, movies, chrome)
                    ScrapbookBoard.ACTIVITIES -> ActivitiesBoard(activityState, activities, chrome)
                    ScrapbookBoard.TRIPS -> TripsBoard(tripState, trips, chrome)
                }
            }
        }
        when (board) {
            ScrapbookBoard.PLACES -> {
                val editor = state.editor
                val selected = state.selected
                when {
                    editor != null -> EditorSheet(editor, state, viewModel)
                    selected != null -> key(selected.id) { DetailSheet(selected, state, viewModel) { pick(selected.id) } }
                }
            }
            ScrapbookBoard.MOVIES -> {
                val editor = movieState.editor
                val selected = movieState.selected
                val tonight = movieState.tonight
                when {
                    editor != null -> MovieEditorSheet(editor, movieState, movies)
                    selected != null -> key(selected.id) { MovieDetailSheet(selected, movieState, movies) }
                    tonight != null -> {
                        val pool = remember(movieState.movies, movieState.filters) {
                            movieState.movies.tonightPool(movieState.filters).size
                        }
                        TonightTicket(tonight, pool, movies)
                    }
                }
            }
            ScrapbookBoard.ACTIVITIES -> {
                val editor = activityState.editor
                val selected = activityState.selected
                val dealt = activityState.dealt
                when {
                    editor != null -> AdventureEditorSheet(editor, activityState, activities)
                    selected != null -> key(selected.id) {
                        AdventureSheet(selected, activityState, activities) { pick(selected.id) }
                    }
                    dealt != null -> DealtPostcard(dealt, activityState, activities)
                }
            }
            ScrapbookBoard.TRIPS -> {
                val editor = tripState.editor
                val ticket = tripState.ticket
                val selected = tripState.selected
                when {
                    editor != null -> TripEditorSheet(editor, tripState, trips)
                    ticket != null -> TicketEditorSheet(ticket, tripState, trips)
                    selected != null -> key(selected.id) { TripSheet(selected, tripState, trips) { pick(selected.id) } }
                }
            }
        }
    }
}

@Composable
private fun PlacesBoard(state: PlacesState, vm: PlacesViewModel, chrome: ScrapbookChrome) {
    val all = remember(state.places, state.moves) { state.positionedPlaces() }
    val matching = remember(all, state.filters) { all.filter { it.matches(state.filters) } }
    val visible = remember(matching, state.filters.status) {
        matching.filter { state.filters.status == null || it.status == state.filters.status }
    }
    val menu = remember(state.dishes, state.filters, state.shuffleOrder) {
        state.dishes.menu(state.filters, state.shuffleOrder)
    }
    val error = state.error ?: state.loadError
    val loaded = if (state.orderAgain) state.dishesLoaded else state.loaded
    val empty = if (state.orderAgain) menu.isEmpty() else visible.isEmpty()
    ScrapbookPage(state.loading && !loaded && empty, error, vm::retry, { PlacesMasthead(state, vm, matching, chrome) }) {
        if (chrome.canvas && !state.orderAgain) {
            BoardCanvas(all, visible, state.filters, vm::move, state.added, vm::addedSeen,
                { fit -> BoardDock(chrome, !state.busy, { vm.add() }, fit = fit) }) { place, viewport, lifted ->
                PlaceCard(place, vm, state.busy, viewport, lifted)
            }
        } else {
            DottedPaper()
            PlaceGrid(visible, menu, state.orderAgain, state.grouped, state.shuffleOrder.isNotEmpty(), state.busy,
                rememberBoardGrid(state.orderAgain to state.filters), vm)
            LaunchedEffect(state.added) { if (state.added != null) vm.addedSeen() }
            BoardDock(chrome, !state.busy, { vm.add() }, Modifier.align(Alignment.BottomCenter).padding(12.dp),
                views = !state.orderAgain)
        }
        if (empty && loaded && error == null) {
            val status = state.filters.status
            val hidden = if (state.orderAgain) state.dishes.isNotEmpty() else all.any { status == null || it.status == status }
            EmptyBoard(when {
                state.orderAgain -> "Mark a dish ♥ LOVED on a receipt to save it here."
                status == PlaceStatus.Visited -> "Tap “We went!” on a ticket to make your first print."
                else -> "Save a Reel, a Maps link or a place you’d like to try."
            }, if (hidden) ({ vm.filter(PlacesFilters(status = status)) }) else null)
        }
    }
}

@Composable
private fun PlaceCard(place: Place, vm: PlacesViewModel, busy: Boolean, viewport: BoardViewport? = null, lifted: Boolean = false) {
    if (place.status == PlaceStatus.Wanted) Ticket(place, vm, busy, viewport, lifted) else Memory(place, vm, viewport, lifted)
}

/**
 * The grid state of a board in grid view. It jumps back to the top whenever [filters] change (a search keystroke,
 * a chip, a tab) without rebuilding the grid, so cards already composed are reused rather than thrown away.
 */
@Composable
internal fun rememberBoardGrid(filters: Any): LazyStaggeredGridState {
    val grid = rememberLazyStaggeredGridState()
    val seen = remember { FiltersSeen(filters) }
    // Before this frame's measure, so the filtered list is laid out from the top rather than kept at the old item.
    SideEffect {
        if (seen.filters != filters) {
            seen.filters = filters
            grid.requestScrollToItem(0)
        }
    }
    return grid
}

private class FiltersSeen(var filters: Any)

// Lazy content types: cards of one kind reuse each other's compositions on scroll.
private const val SECTION = "section"
private const val SHUFFLE = "shuffle"
private const val DISH = "dish"
private const val PLACE_TICKET = "ticket"
private const val PLACE_MEMORY = "memory"

@Composable
private fun PlaceGrid(
    visible: List<Place>,
    menu: List<OrderAgainItem>,
    orderAgain: Boolean,
    grouped: Boolean,
    shuffled: Boolean,
    busy: Boolean,
    grid: LazyStaggeredGridState,
    vm: PlacesViewModel,
) {
    val full = StaggeredGridItemSpan.FullLine
    val places = remember(visible, grouped) { visible.sections(grouped) { it.area } }
    val dishes = remember(menu, grouped) { menu.sections(grouped) { it.area } }
    val picked = if (shuffled) menu.firstOrNull() else null
    LazyVerticalStaggeredGrid(
        columns = StaggeredGridCells.Adaptive(156.dp),
        modifier = Modifier.widthIn(max = 1000.dp).fillMaxSize(),
        state = grid,
        contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 80.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalItemSpacing = 16.dp,
    ) {
        if (orderAgain) {
            if (menu.isNotEmpty()) {
                item(key = SHUFFLE, contentType = SHUFFLE, span = full) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("What should we eat?", Modifier.weight(1f), style = Heading)
                            PaperButton("Shuffle", vm::shuffle, fill = Tomato, color = CardPaper, enabled = menu.size > 1)
                        }
                        if (picked != null) {
                            Text("How about the ${picked.name} at ${picked.placeName}?",
                                style = handStyleFor(picked.lovedBy), color = inkFor(picked.lovedBy))
                        }
                    }
                }
            }
            dishes.forEachIndexed { index, (area, rows) ->
                if (area != null) item(key = "$SECTION:$index", contentType = SECTION, span = full) { Section(area, rows.size) }
                items(rows, key = { it.key }, contentType = { DISH }) { dish ->
                    DishCard(dish, vm, picked != null && dish.key == picked.key)
                }
            }
        } else {
            places.forEachIndexed { index, (area, rows) ->
                if (area != null) item(key = "$SECTION:$index", contentType = SECTION, span = full) { Section(area, rows.size) }
                items(rows, key = { it.id },
                    contentType = { if (it.status == PlaceStatus.Wanted) PLACE_TICKET else PLACE_MEMORY }) { place ->
                    PlaceCard(place, vm, busy)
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

private val PlaceSorts = listOf("recent" to "Newest", "rating" to "Top rated", "visited" to "Last visited", "name" to "A–Z")

@Composable
private fun PlacesMasthead(state: PlacesState, vm: PlacesViewModel, matching: List<Place>, chrome: ScrapbookChrome) {
    val f = state.filters
    val wanted = remember(matching) { matching.count { it.status == PlaceStatus.Wanted } }
    val tabs = remember(vm, wanted, matching.size, state.loaded, state.orderAgain, f.status) {
        BoardTab.entries.map { tab ->
            val active = if (state.orderAgain) tab == BoardTab.Again else tab != BoardTab.Again && tab.status == f.status
            val (count, weight) = when (tab) {
                BoardTab.Wanted -> wanted to 1.35f
                BoardTab.Visited -> matching.size - wanted to 1.1f
                BoardTab.All -> null to .6f
                BoardTab.Again -> null to 1.2f
            }
            InkTab(tab.label, count.takeIf { state.loaded }, weight, active) { vm.switchTab(tab) }
        }
    }
    val categories = remember(state.meta) { state.meta.categoryChoices() }
    val areas = remember(state.meta) { state.meta?.areas.orEmpty().map { it to it } }
    Column(Modifier.fillMaxWidth()) {
        InkTabs(tabs)
        FilterRow {
            people(f.addedBy) { vm.filter(f.copy(addedBy = it)) }
            if (!state.orderAgain) {
                item(key = "category") {
                    ChoiceMenu("Category", f.category, categories, compact = true) {
                        vm.filter(f.copy(category = it))
                    }
                }
                item(key = "area") {
                    ChoiceMenu("Area", f.area, areas, compact = true) {
                        vm.filter(f.copy(area = it))
                    }
                }
                if (!chrome.canvas) item(key = "sort") {
                    ChoiceMenu("Sort", f.sort, PlaceSorts, allowAll = false, compact = true) {
                        vm.filter(f.copy(sort = it ?: "recent"))
                    }
                }
            }
            if (!chrome.canvas || state.orderAgain) item(key = "grouped") { TogglePill("Neighbourhood", state.grouped, vm::group) }
        }
    }
}
