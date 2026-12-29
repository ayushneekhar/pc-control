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
    val busy = state.busy
    val done = card.status == AdventureStatus.Done
    val actions = remember(card, vm) { buildList {
        add(SheetAction("Edit details & links") { vm.edit(card) })
        add(SheetAction(if (card.pinned) "Unpin" else "Pin to the top") { vm.pin(card) })
        if (done) add(SheetAction("Move back to ideas", Ask("Move back to ideas?",
            "The date and “do it again” are cleared; ratings, photos and comments stay.", "Move back")) { vm.toggle(card) })
        if (card.boardX != null) add(SheetAction("Reset board position", RESET_POSITION) { vm.resetPosition(card) })
        add(SheetAction("Delete activity", Ask("Delete ${card.title}?",
            "Both ratings, all comments and photos will be removed from your shared scrapbook.", "Delete")) { vm.delete(card) })
    } }
    // Kept across recompositions so the filmstrip can skip while the rest of the sheet changes.
    val photoActions = remember(card, vm, addPhotos) {
        PhotoActions(addPhotos, { photo, body -> vm.patchPhoto(card, photo, body) }) { vm.deletePhoto(card, it) }
    }
    val heading = remember(card.kind, card.venue, card.area) {
        listOf(card.kind.label, card.whereabouts).filter { it.isNotEmpty() }.joinToString(" · ")
    }
    val facts = remember(card.effort, card.duration, card.setting, card.budget) {
        listOf(card.effort.label, card.facts).filter { it.isNotEmpty() }.joinToString(" · ")
    }
    ScrapbookSheet(card.title, state.error, vm::dismiss, actions, !busy, footer = { UploadProgress(vm.uploadProgress) }) {
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(heading, style = Small, fontWeight = FontWeight.Bold)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                EffortDots(card.effort)
                Text(facts, style = Small, color = Sepia)
            }
            Text("from ${card.addedByName}", style = handStyleFor(card.addedBy), color = inkFor(card.addedBy))
        }
        Filmstrip(card.photos, vm, busy, photoActions) { lightbox = it }
        if (done) Row(verticalAlignment = Alignment.CenterVertically) {
            val stamp = remember(card.doneAt) { listOfNotNull("DID IT", stampDate(card.doneAt, year = true)).joinToString(" · ") }
            DateStamp(stamp)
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
            Chips(YesNo, card.doAgain?.let { if (it) "yes" else "no" }, !busy) { answer ->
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

private val YesNo = listOf("yes" to "Yes", "no" to "No")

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
    // Callbacks read the latest fields through one State instead of capturing them, so they keep their identity across
    // keystrokes and only the Field being typed in recomposes.
    val latest = rememberUpdatedState(f)
    val change: ((ActivityRequest) -> ActivityRequest) -> Unit = remember(vm) { { edit -> vm.change(edit(latest.value)) } }
    val doneLabel = remember(f.doneAt) { "Did it · ${stampDate(f.doneAt, year = true) ?: "Today"}" }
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
                PaperButton(if (status == AdventureStatus.Idea) "An idea" else "We did it", { change { it.copy(status = status) } },
                    Modifier.weight(1f), if (active) Ink else Kraft, if (active) Paper else Ink, enabled)
            }
        }
        if (f.status == AdventureStatus.Done) {
            PaperButton(doneLabel, { showCalendar = true }, enabled = enabled)
        }
        if (editor.resolving) {
            Text("Reading that link…", style = Hand)
        } else {
            editor.hint?.let { Text(it, style = Small, maxLines = 3, color = Sepia) }
            if (editing || editor.hasLink) Field("Title", f.title, enabled) { v -> change { it.copy(title = v) } }
            // The first three always have a value, so tapping the active chip leaves it alone.
            FacetChips("What kind?", KindFacets, f.kind, enabled) { v -> change { it.copy(kind = v ?: it.kind) } }
            FacetChips("How much effort?", EffortFacets, f.effort, enabled) { v -> change { it.copy(effort = v ?: it.effort) } }
            FacetChips("Indoors or outdoors?", SettingFacets, f.setting, enabled) { v ->
                change { it.copy(setting = v ?: it.setting) }
            }
            FacetChips("How long? (optional)", TimeFacets, f.duration, enabled) { v -> change { it.copy(duration = v) } }
            FacetChips("Budget? (optional)", BudgetFacets, f.budget, enabled) { v -> change { it.copy(budget = v) } }
            Field("Venue", f.venue, enabled) { v -> change { it.copy(venue = v) } }
            Field("Area", f.area, enabled) { v -> change { it.copy(area = v) } }
            Field("Google Maps link", f.mapsUrl, enabled) { v -> change { it.copy(mapsUrl = v) } }
            Field("Reel or website", f.linkUrl, enabled) { v -> change { it.copy(linkUrl = v) } }
            Field("Notes", f.notes, enabled, lines = 3) { v -> change { it.copy(notes = v) } }
        }
    }
    if (showCalendar) DateDialog(f.doneAt, { showCalendar = false }) { v -> change { it.copy(doneAt = v) } }
}

// Each facet's chip choices, built once rather than on every keystroke in the editor.
private val KindFacets by lazy { AdventureKind.entries.choices() }
private val EffortFacets by lazy { Effort.entries.choices() }
private val SettingFacets by lazy { Setting.entries.choices() }
private val TimeFacets by lazy { TimeNeeded.entries.choices() }
private val BudgetFacets by lazy { Budget.entries.choices() }

@Composable
private fun FacetChips(
    label: String,
    choices: List<Pair<String, String>>,
    value: String?,
    enabled: Boolean,
    change: (String?) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = Small, color = Sepia)
        Chips(choices, value, enabled, change)
    }
}
