package com.neekhar.pccontrol.feature.places

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun MoviesBoard(state: MoviesState, vm: MoviesViewModel, chrome: ScrapbookChrome) {
    val all = remember(state.movies, state.moves) { state.positionedMovies() }
    val matching = remember(all, state.filters) { all.filter { it.matches(state.filters) } }
    val visible = remember(matching, state.filters.status) {
        matching.filter { state.filters.status == null || it.status == state.filters.status }
    }
    val card: @Composable (Movie, BoardViewport?, Boolean) -> Unit = { movie, viewport, lifted ->
        if (movie.status == MovieStatus.Wanted) MovieTicket(movie, vm, state.busy, viewport, lifted)
        else MoviePrint(movie, vm, viewport, lifted)
    }
    val error = state.error ?: state.loadError
    ScrapbookPage(state.loading && !state.loaded && state.movies.isEmpty(), error, vm::retry, { MoviesMasthead(state, vm, matching, chrome) }) {
        if (chrome.canvas) {
            BoardCanvas(all, visible, state.filters, vm::move, state.added, vm::addedSeen,
                { fit -> BoardDock(chrome, !state.busy, vm::add, fit = fit) }) { movie, viewport, lifted ->
                card(movie, viewport, lifted)
            }
        } else {
            DottedPaper()
            LazyVerticalStaggeredGrid(
                columns = StaggeredGridCells.Adaptive(156.dp),
                modifier = Modifier.widthIn(max = 1000.dp).fillMaxSize(),
                state = rememberBoardGrid(state.filters),
                contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 80.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalItemSpacing = 16.dp,
            ) {
                items(visible, key = { it.id },
                    contentType = { if (it.status == MovieStatus.Wanted) MOVIE_TICKET else MOVIE_PRINT }) { movie ->
                    card(movie, null, false)
                }
            }
            LaunchedEffect(state.added) { if (state.added != null) vm.addedSeen() }
            BoardDock(chrome, !state.busy, vm::add, Modifier.align(Alignment.BottomCenter).padding(12.dp))
        }
        if (visible.isEmpty() && state.loaded && error == null) {
            val status = state.filters.status
            val hidden = all.any { status == null || it.status == status }
            EmptyBoard(if (status == MovieStatus.Watched) "Tap “Watched it!” on a ticket to hang your first poster."
                else "Save a film or show you’d like to watch together.",
                if (hidden) ({ vm.filter(MoviesFilters(status = status)) }) else null)
        }
    }
}

// Lazy content types, so tickets reuse tickets and posters reuse posters on scroll.
private const val MOVIE_TICKET = "movie-ticket"
private const val MOVIE_PRINT = "movie-print"

private val MovieTabs = listOf(MovieStatus.Wanted to 1.5f, MovieStatus.Watched to 1.2f, null to .7f)
private val MovieSorts = listOf("recent" to "Newest", "rating" to "Top rated", "watched" to "Last watched",
    "runtime" to "Shortest", "title" to "A–Z")

@Composable
private fun MoviesMasthead(state: MoviesState, vm: MoviesViewModel, matching: List<Movie>, chrome: ScrapbookChrome) {
    val f = state.filters
    val wanted = remember(matching) { matching.count { it.status == MovieStatus.Wanted } }
    val tabs = remember(vm, wanted, matching.size, state.loaded, f.status) {
        MovieTabs.map { (status, weight) ->
            val count = if (status == MovieStatus.Wanted) wanted else matching.size - wanted
            InkTab(status?.label ?: "All", count.takeIf { state.loaded && status != null }, weight, f.status == status) {
                vm.switchTab(status)
            }
        }
    }
    val genres = remember(state.meta.genres) { state.meta.genres.map { it.id to it.label } }
    Column(Modifier.fillMaxWidth()) {
        InkTabs(tabs)
        FilterRow {
            item(key = "tonight") {
                PaperButton("Pick tonight", vm::pickTonight, fill = Tomato, color = CardPaper, enabled = wanted > 0, compact = true)
            }
            people(f.addedBy) { vm.filter(f.copy(addedBy = it)) }
            item(key = "jellyfin") { TogglePill("On Jellyfin", f.onJellyfin) { vm.filter(f.copy(onJellyfin = !f.onJellyfin)) } }
            item(key = "short") { TogglePill("< 2h", f.short) { vm.filter(f.copy(short = !f.short)) } }
            item(key = "genre") {
                ChoiceMenu("Genre", f.genre, genres, compact = true) { vm.filter(f.copy(genre = it)) }
            }
            for (kind in MovieKind.entries) {
                item(key = "kind:${kind.name}") {
                    TogglePill(kind.label, f.kind == kind) { vm.filter(f.copy(kind = kind.takeUnless { f.kind == it })) }
                }
            }
            if (!chrome.canvas) item(key = "sort") {
                ChoiceMenu("Sort", f.sort, MovieSorts, allowAll = false, compact = true) {
                    vm.filter(f.copy(sort = it ?: "recent"))
                }
            }
        }
    }
}
