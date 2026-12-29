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
            key(state.filters) {
                LazyVerticalStaggeredGrid(
                    columns = StaggeredGridCells.Adaptive(156.dp),
                    modifier = Modifier.widthIn(max = 1000.dp).fillMaxSize(),
                    contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 80.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalItemSpacing = 16.dp,
                ) {
                    items(visible, key = { it.id }) { movie -> card(movie, null, false) }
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

@Composable
private fun MoviesMasthead(state: MoviesState, vm: MoviesViewModel, matching: List<Movie>, chrome: ScrapbookChrome) {
    val f = state.filters
    val wanted = matching.count { it.status == MovieStatus.Wanted }
    Column(Modifier.fillMaxWidth()) {
        PageTitle(chrome, "Seats for Two", f.query, "Titles, people, quotes or notes") { vm.filter(f.copy(query = it)) }
        InkTabs(listOf(MovieStatus.Wanted to 1.5f, MovieStatus.Watched to 1.2f, null to .7f).map { (status, weight) ->
            val count = if (status == MovieStatus.Wanted) wanted else matching.size - wanted
            InkTab(status?.label ?: "All", count.takeIf { state.loaded && status != null }, weight, f.status == status) {
                vm.switchTab(status)
            }
        })
        FilterRow {
            item {
                PaperButton("Pick tonight", vm::pickTonight, fill = Tomato, color = CardPaper, enabled = wanted > 0, compact = true)
            }
            people(f.addedBy) { vm.filter(f.copy(addedBy = it)) }
            item { TogglePill("On Jellyfin", f.onJellyfin) { vm.filter(f.copy(onJellyfin = !f.onJellyfin)) } }
            item { TogglePill("< 2h", f.short) { vm.filter(f.copy(short = !f.short)) } }
            item {
                ChoiceMenu("Genre", f.genre, state.meta.genres.map { it.id to it.label }, compact = true) { vm.filter(f.copy(genre = it)) }
            }
            MovieKind.entries.forEach { kind ->
                item {
                    TogglePill(kind.label, f.kind == kind) { vm.filter(f.copy(kind = kind.takeUnless { f.kind == it })) }
                }
            }
            if (!chrome.canvas) item {
                ChoiceMenu("Sort", f.sort, listOf("recent" to "Newest", "rating" to "Top rated",
                    "watched" to "Last watched", "runtime" to "Shortest", "title" to "A–Z"), allowAll = false, compact = true) {
                    vm.filter(f.copy(sort = it ?: "recent"))
                }
            }
        }
    }
}
