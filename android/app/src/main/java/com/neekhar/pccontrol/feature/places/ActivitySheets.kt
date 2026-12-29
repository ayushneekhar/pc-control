package com.neekhar.pccontrol.feature.places

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable
internal fun AdventureSheet(card: Adventure, state: ActivitiesState, vm: ActivitiesViewModel, addPhotos: () -> Unit) {
    var lightbox by rememberSaveable { mutableStateOf<Long?>(null) }
    var showCalendar by rememberSaveable { mutableStateOf(false) }
    val progress by vm.uploadProgress.collectAsState()
    val busy = state.busy
    val done = card.status == AdventureStatus.Done
    val actions = buildList {
        add(SheetAction("Edit details & links") { vm.edit(card) })
        add(SheetAction(if (card.pinned) "Unpin" else "Pin to the top") { vm.pin(card) })
        if (done) add(SheetAction("Move back to ideas", Ask("Move back to ideas?",
            "The date and “do it again” are cleared; ratings, photos and comments stay.", "Move back")) { vm.toggle(card) })
        if (card.boardX != null) add(SheetAction("Reset board position", RESET_POSITION) { vm.resetPosition(card) })
        add(SheetAction("Delete activity", Ask("Delete ${card.title}?",
            "Both ratings, all comments and photos will be removed from your shared scrapbook.", "Delete")) { vm.delete(card) })
    }
    ScrapbookSheet(card.title, state.error, vm::dismiss, actions, !busy, footer = {
        progress?.let { Text(it, color = Forest, style = Typewriter, modifier = Modifier.padding(8.dp)) }
    }) {
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(listOf(card.kind.label, card.whereabouts).filter { it.isNotEmpty() }.joinToString(" · "), style = Small,
                fontWeight = FontWeight.Bold)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                EffortDots(card.effort)
                Text(listOf(card.effort.label, card.facts).filter { it.isNotEmpty() }.joinToString(" · "), style = Small, color = Sepia)
            }
            Text("from ${card.addedByName}", style = handStyleFor(card.addedBy), color = inkFor(card.addedBy))
        }
        Filmstrip(card.photos, vm, busy, PhotoActions(addPhotos, { photo, body -> vm.patchPhoto(card, photo, body) }) {
            vm.deletePhoto(card, it)
        }) { lightbox = it }
        if (done) Row(verticalAlignment = Alignment.CenterVertically) {
            DateStamp(listOfNotNull("DID IT", stampDate(card.doneAt, year = true)).joinToString(" · "))
            Spacer(Modifier.weight(1f))
            PaperButton("Change date", { showCalendar = true }, enabled = !busy, compact = true)
        } else {
            BigButton("We did it!", !busy) { vm.toggle(card) }
        }
        if (done || card.ratingAyush != null || card.ratingAmrita != null) {
            RatingRows(card.ratingAyush, card.ratingAmrita, card.ratingAvg, vm.amrita, busy, stars = false) { vm.rate(card, it) }
        }
        if (done) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Would we do it again?", Modifier.weight(1f), style = Hand)
            Chips(listOf("yes" to "Yes", "no" to "No"), card.doAgain?.let { if (it) "yes" else "no" }, !busy) { answer ->
                vm.doAgain(card, answer?.let { it == "yes" })
            }
        }
        AdventureLinks(card)
        card.notes?.let { Text(it, style = handStyleFor(card.addedBy), color = inkFor(card.addedBy)) }
        Comments(card.comments, vm.amrita, busy, { body, sent -> vm.comment(card, body, sent) }) { vm.deleteComment(card, it) }
    }
    if (showCalendar) DateDialog(card.doneAt, { showCalendar = false }) { vm.patch(card, ActivityRequest(doneAt = it)) }
    lightbox?.let { id ->
        val index = card.photos.indexOfFirst { it.id == id }
        if (index >= 0) Lightbox(card.photos, index, vm) { lightbox = null }
    }
}

@Composable
private fun AdventureLinks(card: Adventure) {
    val context = LocalContext.current
    val label = if (card.linkUrl?.contains("instagram.com/") == true) "Reel" else "Link"
    val links = listOf("Maps" to card.mapsLink(), label to card.linkUrl).filter { !it.second.isNullOrBlank() }
    if (links.isEmpty()) return
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        links.forEach { (name, url) -> PaperButton("$name ↗", { context.openLink(url.orEmpty()) }, Modifier.weight(1f)) }
    }
}

@Composable
internal fun AdventureEditorSheet(editor: ActivityEditor, state: ActivitiesState, vm: ActivitiesViewModel) {
    val f = editor.fields
    val editing = editor.original != null
    val enabled = !state.busy
    var showCalendar by rememberSaveable { mutableStateOf(false) }
    ScrapbookSheet(if (editing) "Edit activity" else "Add an activity", state.error, vm::dismiss, footer = { close ->
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PaperButton("Cancel", close, enabled = enabled)
            PaperButton(if (state.busy) "Saving…" else if (editing) "Save changes" else "Save postcard", vm::save, Modifier.weight(1f),
                Forest, CardPaper, enabled && !editor.resolving && !f.title.isNullOrBlank())
        }
    }) {
        if (!editing) PaperField(editor.input, { vm.input(it) }, Modifier.fillMaxWidth(),
            "What shall we do? Or paste a link", enabled)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            AdventureStatus.entries.forEach { status ->
                val active = status == f.status
                PaperButton(if (status == AdventureStatus.Idea) "An idea" else "We did it", { vm.change(f.copy(status = status)) },
                    Modifier.weight(1f), if (active) Ink else Kraft, if (active) Paper else Ink, enabled)
            }
        }
        if (f.status == AdventureStatus.Done) {
            PaperButton("Did it · ${stampDate(f.doneAt, year = true) ?: "Today"}", { showCalendar = true }, enabled = enabled)
        }
        if (editor.resolving) {
            Text("Reading that link…", style = Hand)
        } else {
            editor.hint?.let { Text(it, style = Small, maxLines = 3, color = Sepia) }
            if (editing || editor.hasLink) Field("Title", f.title, enabled) { vm.change(f.copy(title = it)) }
            // The first three always have a value, so tapping the active chip leaves it alone.
            FacetChips("What kind?", AdventureKind.entries, f.kind, enabled) { vm.change(f.copy(kind = it ?: f.kind)) }
            FacetChips("How much effort?", Effort.entries, f.effort, enabled) { vm.change(f.copy(effort = it ?: f.effort)) }
            FacetChips("Indoors or outdoors?", Setting.entries, f.setting, enabled) { vm.change(f.copy(setting = it ?: f.setting)) }
            FacetChips("How long? (optional)", TimeNeeded.entries, f.duration, enabled) { vm.change(f.copy(duration = it)) }
            FacetChips("Budget? (optional)", Budget.entries, f.budget, enabled) { vm.change(f.copy(budget = it)) }
            Field("Venue", f.venue, enabled) { vm.change(f.copy(venue = it)) }
            Field("Area", f.area, enabled) { vm.change(f.copy(area = it)) }
            Field("Google Maps link", f.mapsUrl, enabled) { vm.change(f.copy(mapsUrl = it)) }
            Field("Reel or website", f.linkUrl, enabled) { vm.change(f.copy(linkUrl = it)) }
            Field("Notes", f.notes, enabled, lines = 3) { vm.change(f.copy(notes = it)) }
        }
    }
    if (showCalendar) DateDialog(f.doneAt, { showCalendar = false }) { vm.change(f.copy(doneAt = it)) }
}

@Composable
private fun FacetChips(label: String, options: List<Facet>, value: String?, enabled: Boolean, change: (String?) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = Small, color = Sepia)
        Chips(options.choices(), value, enabled, change)
    }
}
