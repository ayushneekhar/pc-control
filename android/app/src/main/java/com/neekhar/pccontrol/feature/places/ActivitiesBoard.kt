package com.neekhar.pccontrol.feature.places

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** "Little Adventures": a blank postcard for every idea, stamped once we've done it. */
@Composable
internal fun ActivitiesBoard(state: ActivitiesState, vm: ActivitiesViewModel, chrome: ScrapbookChrome) {
    val all = remember(state.activities, state.moves) { state.positioned() }
    val matching = remember(all, state.filters) { all.filter { it.matches(state.filters) } }
    val visible = remember(matching, state.filters.status) {
        matching.filter { state.filters.status == null || it.status == state.filters.status }
    }
    val card: @Composable (Adventure, BoardViewport?, Boolean) -> Unit = { item, viewport, lifted ->
        if (item.status == AdventureStatus.Idea) IdeaPostcard(item, vm, state.busy, viewport, lifted)
        else StampedPostcard(item, vm, viewport, lifted)
    }
    val error = state.error ?: state.loadError
    ScrapbookPage(state.loading && !state.loaded && state.activities.isEmpty(), error, vm::retry,
        { ActivitiesMasthead(state, vm, matching, chrome) }) {
        if (chrome.canvas) {
            BoardCanvas(all, visible, state.filters, vm::move, state.added, vm::addedSeen,
                { fit -> BoardDock(chrome, !state.busy, vm::add, fit = fit) }) { item, viewport, lifted ->
                card(item, viewport, lifted)
            }
        } else {
            DottedPaper()
            LazyVerticalStaggeredGrid(
                // Postcards are landscape, so a phone gets one column of them.
                columns = StaggeredGridCells.Adaptive(300.dp),
                modifier = Modifier.widthIn(max = 1000.dp).fillMaxSize(),
                state = rememberBoardGrid(state.filters),
                contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 80.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalItemSpacing = 12.dp,
            ) {
                items(visible, key = { it.id }, contentType = { it.postcardType() }) { item -> card(item, null, false) }
            }
            LaunchedEffect(state.added) { if (state.added != null) vm.addedSeen() }
            BoardDock(chrome, !state.busy, vm::add, Modifier.align(Alignment.BottomCenter).padding(12.dp))
        }
        if (visible.isEmpty() && state.loaded && error == null) {
            val status = state.filters.status
            val hidden = all.any { status == null || it.status == status }
            EmptyBoard(if (status == AdventureStatus.Done) "Tap “We did it!” on a postcard to stamp your first one."
                else "Jot down something you’d like to do together.",
                if (hidden) ({ vm.filter(ActivitiesFilters(status = status)) }) else null)
        }
    }
}

/** Ideas, photo postcards and stamped blanks are laid out differently, so each reuses only its own kind. */
private fun Adventure.postcardType() = when {
    status == AdventureStatus.Idea -> "postcard-idea"
    cover != null -> "postcard-photo"
    else -> "postcard-stamped"
}

private val AdventureTabs = listOf(AdventureStatus.Idea, AdventureStatus.Done, null)
private val ActivitySorts = listOf("recent" to "Newest", "rating" to "Top rated", "done" to "Last done", "title" to "A–Z")

// The facet menus never change, so their choices are built once.
private val KindChoices by lazy { AdventureKind.entries.choices() }
private val EffortChoices by lazy { Effort.entries.choices() }
private val TimeChoices by lazy { TimeNeeded.entries.choices() }
private val SettingChoices by lazy { (Setting.entries - Setting.Either).choices() }
private val BudgetChoices by lazy { Budget.entries.choices() }

@Composable
private fun ActivitiesMasthead(state: ActivitiesState, vm: ActivitiesViewModel, matching: List<Adventure>, chrome: ScrapbookChrome) {
    val f = state.filters
    val ideas = remember(matching) { matching.count { it.status == AdventureStatus.Idea } }
    val tabs = remember(vm, ideas, matching.size, state.loaded, f.status) {
        AdventureTabs.map { status ->
            val count = if (status == AdventureStatus.Idea) ideas else matching.size - ideas
            InkTab(status?.label ?: "All", count.takeIf { state.loaded && status != null }, 1f, f.status == status) {
                vm.switchTab(status)
            }
        }
    }
    // Which shuffles have anything to deal, worked out once per list or filter change rather than per recomposition.
    val dealable = remember(state.activities, f) {
        Shuffle.entries.associateWith { state.activities.pool(it, f).isNotEmpty() }
    }
    Column(Modifier.fillMaxWidth()) {
        InkTabs(tabs)
        FilterRow {
            for (shuffle in Shuffle.entries) {
                item(key = "deal:${shuffle.name}") {
                    PaperButton(shuffle.label, { vm.deal(shuffle) }, fill = if (shuffle == Shuffle.Tonight) Tomato else Mustard,
                        color = if (shuffle == Shuffle.Tonight) CardPaper else Espresso,
                        enabled = dealable[shuffle] == true, compact = true)
                }
            }
            people(f.addedBy) { vm.filter(f.copy(addedBy = it)) }
            item(key = "kind") {
                ChoiceMenu("Kind", f.kind, KindChoices, compact = true) { vm.filter(f.copy(kind = it)) }
            }
            item(key = "effort") {
                ChoiceMenu("Effort", f.effort, EffortChoices, compact = true) { vm.filter(f.copy(effort = it)) }
            }
            item(key = "time") {
                ChoiceMenu("Time", f.duration, TimeChoices, compact = true) { vm.filter(f.copy(duration = it)) }
            }
            item(key = "setting") {
                ChoiceMenu("In or out", f.setting, SettingChoices, compact = true) {
                    vm.filter(f.copy(setting = it))
                }
            }
            item(key = "budget") {
                ChoiceMenu("Budget", f.budget, BudgetChoices, compact = true) { vm.filter(f.copy(budget = it)) }
            }
            if (!chrome.canvas) item(key = "sort") {
                ChoiceMenu("Sort", f.sort, ActivitySorts, allowAll = false, compact = true) {
                    vm.filter(f.copy(sort = it ?: "recent"))
                }
            }
        }
    }
}
