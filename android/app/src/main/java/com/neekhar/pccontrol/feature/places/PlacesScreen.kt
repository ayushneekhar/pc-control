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
 * The shared scrapbook: Places, Movies and Activities, a page turn apart. [initialBoard] and [initialItem] come from
 * Home or a deep link; without them the last open chapter returns.
 */
@Composable
fun PlacesScreen(
    viewModel: PlacesViewModel,
    movies: MoviesViewModel,
    activities: ActivitiesViewModel,
    onBack: () -> Unit,
    initialBoard: String? = null,
    initialItem: Long? = null,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val movieState by movies.uiState.collectAsStateWithLifecycle()
    val activityState by activities.uiState.collectAsStateWithLifecycle()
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

    val heading = when (board) {
        ScrapbookBoard.PLACES -> ChapterHeading("Table for Two", state.filters.query,
            if (state.orderAgain) "Dishes, places or notes" else "Places, dishes or notes") {
            viewModel.filter(state.filters.copy(query = it))
        }
        ScrapbookBoard.MOVIES -> ChapterHeading("Seats for Two", movieState.filters.query,
            "Titles, people, quotes or notes") { movies.filter(movieState.filters.copy(query = it)) }
        ScrapbookBoard.ACTIVITIES -> ChapterHeading("Little Adventures", activityState.filters.query,
            "Ideas, places or notes") { activities.filter(activityState.filters.copy(query = it)) }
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
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_PHOTOS)) { uris ->
        target?.let {
            if (board == ScrapbookBoard.ACTIVITIES) activities.upload(context, it, uris) else viewModel.upload(context, it, uris)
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
    LifecycleResumeEffect(viewModel, movies, activities, board) {
        refresh(board)
        onPauseOrDispose { }
    }
    // Fetch the other chapters too, so that turning to one shows it filled in.
    LaunchedEffect(viewModel, movies, activities) {
        delay(600)
        if (!viewModel.uiState.value.loaded && board != ScrapbookBoard.PLACES) viewModel.refresh()
        if (!movies.uiState.value.loaded && board != ScrapbookBoard.MOVIES) movies.refresh()
        if (!activities.uiState.value.loaded && board != ScrapbookBoard.ACTIVITIES) activities.refresh()
    }
    var opened by rememberSaveable(initialBoard, initialItem) { mutableStateOf(initialItem == null) }
    LaunchedEffect(opened) {
        if (opened || initialItem == null) return@LaunchedEffect
        opened = true
        when (board) {
            ScrapbookBoard.PLACES -> viewModel.open(initialItem)
            ScrapbookBoard.MOVIES -> movies.open(initialItem)
            ScrapbookBoard.ACTIVITIES -> activities.open(initialItem)
        }
    }
    BackHandler(searching) { closeSearch() }

    val chrome = ScrapbookChrome(canvas) { canvas = it }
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
                    tonight != null -> TonightTicket(tonight, movieState.movies.tonightPool(movieState.filters).size, movies)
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
            key(state.orderAgain, state.filters) { PlaceGrid(visible, menu, state, vm) }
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

@Composable
private fun PlaceGrid(
    visible: List<Place>,
    menu: List<OrderAgainItem>,
    state: PlacesState,
    vm: PlacesViewModel,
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
            if (menu.isNotEmpty()) {
                item(key = "shuffle", span = full) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("What should we eat?", Modifier.weight(1f), style = Heading)
                            PaperButton("Shuffle", vm::shuffle, fill = Tomato, color = CardPaper, enabled = menu.size > 1)
                        }
                        if (state.shuffleOrder.isNotEmpty()) {
                            val pickDish = menu.first()
                            Text("How about the ${pickDish.name} at ${pickDish.placeName}?",
                                style = handStyleFor(pickDish.lovedBy), color = inkFor(pickDish.lovedBy))
                        }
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
                items(rows, key = { it.id }) { place -> PlaceCard(place, vm, state.busy) }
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
    Column(Modifier.fillMaxWidth()) {
        InkTabs(BoardTab.entries.map { tab ->
            val active = if (state.orderAgain) tab == BoardTab.Again else tab != BoardTab.Again && tab.status == f.status
            val (count, weight) = when (tab) {
                BoardTab.Wanted -> wanted to 1.35f
                BoardTab.Visited -> matching.size - wanted to 1.1f
                BoardTab.All -> null to .6f
                BoardTab.Again -> null to 1.2f
            }
            InkTab(tab.label, count.takeIf { state.loaded }, weight, active) { vm.switchTab(tab) }
        })
        FilterRow {
            people(f.addedBy) { vm.filter(f.copy(addedBy = it)) }
            if (!state.orderAgain) {
                item {
                    ChoiceMenu("Category", f.category, state.meta.categoryChoices(), compact = true) {
                        vm.filter(f.copy(category = it))
                    }
                }
                item {
                    ChoiceMenu("Area", f.area, state.meta?.areas.orEmpty().map { it to it }, compact = true) {
                        vm.filter(f.copy(area = it))
                    }
                }
                if (!chrome.canvas) item {
                    ChoiceMenu("Sort", f.sort, listOf("recent" to "Newest", "rating" to "Top rated",
                        "visited" to "Last visited", "name" to "A–Z"), allowAll = false, compact = true) {
                        vm.filter(f.copy(sort = it ?: "recent"))
                    }
                }
            }
            if (!chrome.canvas || state.orderAgain) item { TogglePill("Neighbourhood", state.grouped, vm::group) }
        }
    }
}
