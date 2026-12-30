package com.neekhar.pccontrol.feature.places

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.neekhar.pccontrol.core.ui.rememberReducedMotion

// Cover decode bounds: a 300dp adaptive column tops out near 600dp.
private val CoverGrid = DpSize(600.dp, 150.dp)

/** "Away Together": a boarding pass for every trip, with its tickets and bookings tucked inside. */
@Composable
internal fun TripsBoard(state: TripsState, vm: TripsViewModel, chrome: ScrapbookChrome) {
    val all = remember(state.trips, state.moves) { state.positioned() }
    val matching = remember(all, state.filters) { all.filter { it.matches(state.filters) } }
    val visible = remember(matching, state.filters.status) {
        matching.filter { state.filters.status == null || it.status == state.filters.status }
    }
    val error = state.error ?: state.loadError
    ScrapbookPage(state.loading && !state.loaded && state.trips.isEmpty(), error, vm::retry,
        { TripsMasthead(state, vm, matching) }) {
        if (chrome.canvas) {
            BoardCanvas(all, visible, state.filters, vm::move, state.added, vm::addedSeen,
                { fit -> BoardDock(chrome, !state.busy, vm::add, fit = fit) }) { trip, viewport, lifted ->
                BoardingPass(trip, vm, viewport, lifted)
            }
        } else {
            DottedPaper()
            LazyVerticalStaggeredGrid(
                columns = StaggeredGridCells.Adaptive(300.dp),
                modifier = Modifier.widthIn(max = 1000.dp).fillMaxSize(),
                state = rememberBoardGrid(state.filters),
                contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 80.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalItemSpacing = 12.dp,
            ) {
                items(visible, key = { it.id }, contentType = { if (it.cover != null) "pass-photo" else "pass" }) { trip ->
                    BoardingPass(trip, vm)
                }
            }
            LaunchedEffect(state.added) { if (state.added != null) vm.addedSeen() }
            BoardDock(chrome, !state.busy, vm::add, Modifier.align(Alignment.BottomCenter).padding(12.dp))
        }
        if (visible.isEmpty() && state.loaded && error == null) {
            val status = state.filters.status
            val hidden = state.trips.any { status == null || it.status == status }
            EmptyBoard("Add a trip, then keep its tickets, stay and plans together on its card.",
                if (hidden) ({ vm.filter(TripsFilters(status = status)) }) else null)
        }
    }
}

private val TripTabs = listOf(null, TripStatus.Planned, TripStatus.Upcoming, TripStatus.Completed)

@Composable
private fun TripsMasthead(state: TripsState, vm: TripsViewModel, matching: List<Trip>) {
    val f = state.filters
    val tabs = remember(vm, matching, state.loaded, f.status) {
        TripTabs.map { status ->
            val count = if (status == null) matching.size else matching.count { it.status == status }
            InkTab(status?.label ?: "All", count.takeIf { state.loaded }, if (status == TripStatus.Completed) 1.25f else 1f,
                f.status == status) { vm.switchTab(status) }
        }
    }
    Column(Modifier.fillMaxWidth()) {
        InkTabs(tabs)
        FilterRow { people(f.addedBy) { vm.filter(f.copy(addedBy = it)) } }
    }
}

/** A trip's boarding pass: its cover (or a blank stub), then the typewritten details below a perforation. */
@Composable
private fun BoardingPass(trip: Trip, vm: TripsViewModel, viewport: BoardViewport? = null, lifted: Boolean = false) {
    val ink = inkFor(trip.addedBy)
    val cover = trip.cover
    val dates = remember(trip.startDate, trip.endDate) { trip.dates }
    val number = remember(trip.id) { ticketNumber(trip.id) }
    Print(trip.id, { vm.open(trip.id, trip) }, RoundedCornerShape(6.dp), viewport, lifted) {
        Spacer(Modifier.fillMaxWidth().height(6.dp).background(if (trip.hiddenFromPartner) Mustard else ink))
        Box(Modifier.fillMaxWidth().height(if (cover != null) 150.dp else 64.dp)) {
            if (cover != null) {
                CardPicture(vm, cover.thumbUrl, CoverGrid, Modifier.fillMaxSize().background(Paper), trip.title)
            } else {
                Text("✈", Modifier.align(Alignment.CenterStart).padding(start = 14.dp), style = Heading, fontSize = 30.sp,
                    color = Sepia.copy(alpha = .6f))
            }
            StatusStamp(trip.status, Modifier.align(Alignment.TopEnd).padding(10.dp))
            PinMark(trip.pinned, Modifier.align(Alignment.TopStart).padding(8.dp))
        }
        Perforation()
        Column(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("BOARDING PASS", Modifier.weight(1f), style = Typewriter, fontWeight = FontWeight.Bold, fontSize = 11.sp,
                    color = ink, maxLines = 1)
                Text(number, style = Typewriter, color = Sepia)
            }
            Text(trip.title, style = Heading, maxLines = 2, overflow = TextOverflow.Ellipsis)
            trip.destination?.let { Text(it, style = Small, color = Sepia, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            val facts = remember(dates, trip.tickets.size, trip.hiddenFromPartner) {
                listOfNotNull(
                    dates.takeIf { it.isNotEmpty() },
                    trip.tickets.size.takeIf { it > 0 }?.let { "$it TICKET${if (it == 1) "" else "S"}" },
                ).joinToString(" · ")
            }
            if (facts.isNotEmpty()) Text(facts, style = Typewriter, fontWeight = FontWeight.Bold, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            if (trip.hiddenFromPartner) SurpriseTag()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("from ${trip.addedByName}", Modifier.weight(1f), style = handStyleFor(trip.addedBy), color = ink, maxLines = 1)
                if (trip.ratingAyush != null || trip.ratingAmrita != null) {
                    Box(Modifier.widthIn(max = 200.dp)) {
                        Scores(trip.ratingAyush, trip.ratingAmrita, trip.ratingAvg, "♥", vm.amrita)
                    }
                }
            }
        }
    }
}

/** "UPCOMING", stamped askew in the corner of a pass. */
@Composable
internal fun StatusStamp(status: TripStatus, modifier: Modifier = Modifier) {
    val angle = if (rememberReducedMotion()) 0f else 4f
    val color = when (status) {
        TripStatus.Planned -> Sepia
        TripStatus.Upcoming -> Forest
        TripStatus.Completed -> Tomato
    }
    Text(status.label.uppercase(), modifier.graphicsLayer { rotationZ = angle }.background(CardPaper, RoundedCornerShape(2.dp))
        .border(1.5.dp, color, RoundedCornerShape(2.dp)).padding(horizontal = 6.dp, vertical = 2.dp),
        style = Typewriter, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = color, maxLines = 1)
}

/** Shown to Ayush only: Amrita's app never receives a hidden trip. */
@Composable
internal fun SurpriseTag(modifier: Modifier = Modifier) {
    Text("SURPRISE · HIDDEN FROM AMRITA", modifier.clip(RoundedCornerShape(2.dp)).background(Mustard.copy(alpha = .18f))
        .padding(horizontal = 6.dp, vertical = 2.dp), style = Typewriter, fontSize = 11.sp, fontWeight = FontWeight.Bold,
        color = Mustard, maxLines = 1)
}
