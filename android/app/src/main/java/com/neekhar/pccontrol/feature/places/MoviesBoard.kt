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
        else MoviePrint(movie, vm, state.busy, viewport, lifted)
    }
    val error = state.error ?: state.loadError
    ScrapbookPage(state.loading || state.busy || state.opening, error, vm::retry, { MoviesMasthead(state, vm, matching, chrome) }) {
        if (chrome.canvas) {
            BoardCanvas(all, visible, state.filters, vm::move, { chrome.showCanvas(false) }) { movie, viewport, lifted ->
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
            ViewPill(false, Modifier.align(Alignment.BottomEnd).padding(12.dp)) { chrome.showCanvas(true) }
        }
        if (visible.isEmpty() && !state.loading && error == null) {
            val f = state.filters
            EmptyBoard(when {
                f != MoviesFilters(status = f.status, sort = f.sort) -> "No matches for these filters."
                f.status == MovieStatus.Watched -> "Tap “Watched it!” on a ticket to hang your first poster."
                else -> "Save a film or show you’d like to watch together."
            }) { vm.filter(MoviesFilters(status = f.status)) }
        }
    }
}

@Composable
private fun MoviesMasthead(state: MoviesState, vm: MoviesViewModel, matching: List<Movie>, chrome: ScrapbookChrome) {
    val f = state.filters
    val wanted = matching.count { it.status == MovieStatus.Wanted }
    Column(Modifier.fillMaxWidth().padding(top = 6.dp)) {
        MastheadTitle(chrome, "Seats for Two", if (state.loaded) "$wanted to watch · ${matching.size - wanted} watched" else null,
            !state.busy, vm::refresh)
        InkTabs(listOf(MovieStatus.Wanted to 1.4f, MovieStatus.Watched to 1f, null to .65f).map { (status, weight) ->
            InkTab(status?.label ?: "All", weight, f.status == status) { vm.switchTab(status) }
        })
        SearchRow(f.query, "Search titles, people, quotes or notes", !state.busy, { vm.filter(f.copy(query = it)) }, vm::add)
        FilterRow {
            item {
                PaperButton("Pick tonight", vm::pickTonight, fill = Tomato, color = CardPaper, enabled = wanted > 0)
            }
            people(f.addedBy) { vm.filter(f.copy(addedBy = it)) }
            item { TogglePill("On Jellyfin", f.onJellyfin) { vm.filter(f.copy(onJellyfin = !f.onJellyfin)) } }
            item { TogglePill("< 2h", f.short) { vm.filter(f.copy(short = !f.short)) } }
            item {
                ChoiceMenu("Genre", f.genre, state.meta.genres.map { it.id to it.label }) { vm.filter(f.copy(genre = it)) }
            }
            MovieKind.entries.forEach { kind ->
                item {
                    TogglePill(kind.label, f.kind == kind) { vm.filter(f.copy(kind = kind.takeUnless { f.kind == it })) }
                }
            }
            if (!chrome.canvas) item {
                ChoiceMenu("Sort", f.sort, listOf("recent" to "Newest", "rating" to "Top rated",
                    "watched" to "Last watched", "runtime" to "Shortest", "title" to "A–Z"), allowAll = false) {
                    vm.filter(f.copy(sort = it ?: "recent"))
                }
            }
        }
    }
}
