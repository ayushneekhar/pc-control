@file:OptIn(ExperimentalMaterial3Api::class)

package com.neekhar.pccontrol.feature.places

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** One entry of a sheet's overflow menu. With an [ask], it is confirmed first. */
internal class SheetAction(val label: String, val ask: Ask? = null, val run: () -> Unit)

internal class Ask(val title: String, val message: String, val button: String)

@Composable
internal fun ScrapbookSheet(
    title: String,
    error: String?,
    dismiss: () -> Unit,
    actions: List<SheetAction> = emptyList(),
    canAct: Boolean = true,
    footer: @Composable (close: () -> Unit) -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    var menu by remember { mutableStateOf(false) }
    var asking by remember { mutableStateOf<SheetAction?>(null) }
    val close: () -> Unit = {
        scope.launch { sheet.hide() }.invokeOnCompletion { if (!sheet.isVisible) dismiss() }
    }
    ModalBottomSheet(
        onDismissRequest = dismiss, sheetState = sheet,
        // Keep the top inset outside the sheet. Material otherwise pads the content by (inset - drag offset),
        // so dragging a nearly full-height sheet resizes it, moves its anchor and snaps it back mid-swipe.
        modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)),
        containerColor = Paper, contentColor = Ink,
    ) {
        // ModalBottomSheet already applies the keyboard and navigation bar insets.
        Column(Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, bottom = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), style = Heading, maxLines = 2)
                if (actions.isNotEmpty()) Box {
                    IconButton(onClick = { menu = true }, enabled = canAct) { Icon(Icons.Rounded.MoreVert, "More for $title") }
                    DropdownMenu(menu, { menu = false }, containerColor = CardPaper) {
                        actions.forEach { action ->
                            DropdownMenuItem(text = { Text(action.label, style = Typewriter, fontSize = 14.sp) }, onClick = {
                                menu = false
                                if (action.ask != null) asking = action else action.run()
                            })
                        }
                    }
                }
                IconButton(onClick = close) { Icon(Icons.Rounded.Close, "Close") }
            }
            // A hairline under the title once the page scrolls, so content slides under it instead of clipping at the text.
            val scroll = rememberScrollState()
            HorizontalDivider(color = if (scroll.canScrollBackward) Rule else Color.Transparent)
            Column(Modifier.weight(1f, fill = false).verticalScroll(scroll).padding(top = 12.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
            error?.let { Text(it, style = Small, color = Tomato) }
            footer(close)
        }
    }
    asking?.let { action ->
        action.ask?.let { Confirm(it.title, it.message, it.button, { asking = null }, action.run) }
    }
}

/** Categories to choose from, without the "Other" that stands for none. */
internal fun PlacesMeta?.categoryChoices() =
    this?.categories.orEmpty().filter { it.id != OTHER_CATEGORY }.map { it.id to it.label }

@Composable
internal fun EditorSheet(editor: PlaceEditor, state: PlacesState, vm: PlacesViewModel) {
    val f = editor.fields
    val editing = editor.original != null
    var showCalendar by rememberSaveable { mutableStateOf(false) }
    // Field callbacks read the latest fields through one State instead of capturing them, so they stay the same
    // instance across keystrokes and every Field but the one being typed in skips recomposition.
    val latest = rememberUpdatedState(f)
    val change: ((PlaceRequest) -> PlaceRequest) -> Unit = remember(vm) { { edit -> vm.change(edit(latest.value)) } }
    val categories = remember(state.meta) { state.meta.categoryChoices() }
    val visitedLabel = remember(f.visitedAt) { "Visited · ${stampDate(f.visitedAt, year = true) ?: "Today"}" }
    ScrapbookSheet(if (editing) "Edit place" else "Add place", state.error, vm::dismiss, footer = { close ->
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PaperButton("Cancel", close, enabled = !state.busy)
            PaperButton(if (state.busy) "Saving…" else if (editing) "Save changes" else "Save place", vm::save, Modifier.weight(1f),
                Forest, CardPaper, !state.busy && !editor.resolving && !f.name.isNullOrBlank())
        }
    }) {
        if (!editing) PaperField(editor.input, { vm.input(it) }, Modifier.fillMaxWidth(),
            "Paste a Reel or Maps link, or type a name", !state.busy)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            PlaceStatus.entries.forEach { status ->
                val active = status == f.status
                PaperButton(status.label, { change { it.copy(status = status) } }, Modifier.weight(1f),
                    if (active) Ink else Kraft, if (active) Paper else Ink, !state.busy)
            }
        }
        if (editor.resolving) {
            Text("Looking up this place…", style = Hand)
        } else {
            editor.hint?.let { Text(it, style = Small, maxLines = 3, color = Sepia) }
            if (editing || editor.hasLink) Field("Place name", f.name, !state.busy) { v -> change { it.copy(name = v) } }
            ChoiceMenu("Category", f.category.takeUnless { it == OTHER_CATEGORY }, categories,
                emptyLabel = "No category", enabled = !state.busy) { v -> change { it.copy(category = v ?: OTHER_CATEGORY) } }
            if (f.status == PlaceStatus.Visited) {
                PaperButton(visitedLabel, { showCalendar = true }, enabled = !state.busy)
            }
            Field("Area", f.area, !state.busy) { v -> change { it.copy(area = v) } }
            Field("City", f.city, !state.busy) { v -> change { it.copy(city = v) } }
            Field("Google Maps link", f.mapsUrl, !state.busy) { v -> change { it.copy(mapsUrl = v) } }
            Field("Instagram link", f.instagramUrl, !state.busy) { v -> change { it.copy(instagramUrl = v) } }
            Field("Notes", f.notes, !state.busy, lines = 3) { v -> change { it.copy(notes = v) } }
        }
    }
    if (showCalendar) DateDialog(f.visitedAt, { showCalendar = false }) { v -> change { it.copy(visitedAt = v) } }
}

/** Picks a `YYYY-MM-DD` date, starting from [initial] or today. */
@Composable
internal fun DateDialog(initial: String?, dismiss: () -> Unit, pick: (String) -> Unit) {
    val date = initial?.let { LocalDate.parse(it) } ?: LocalDate.now()
    val picker = rememberDatePickerState(
        initialSelectedDateMillis = date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
        yearRange = 1990..2200,
    )
    DatePickerDialog(
        onDismissRequest = dismiss,
        confirmButton = {
            PaperButton("Set date", {
                picker.selectedDateMillis?.let { millis ->
                    pick(Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate().toString())
                }
                dismiss()
            })
        },
        dismissButton = { PaperButton("Cancel", dismiss) },
    ) { DatePicker(state = picker) }
}

@Composable
internal fun Field(label: String, value: String?, enabled: Boolean, lines: Int = 1, change: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = Small, color = Sepia)
        PaperField(value.orEmpty(), change, Modifier.fillMaxWidth(), label, enabled, lines)
    }
}

@Composable
internal fun DetailSheet(place: Place, state: PlacesState, vm: PlacesViewModel, addPhotos: () -> Unit) {
    var lightbox by rememberSaveable { mutableStateOf<Long?>(null) }
    val visited = place.status == PlaceStatus.Visited
    val actions = remember(place, vm) { buildList {
        add(SheetAction("Edit details & links") { vm.edit(place) })
        add(SheetAction(if (place.pinned) "Unpin" else "Pin to the top") { vm.pin(place) })
        if (visited) add(SheetAction("Move back to wishlist", Ask("Move back to wishlist?",
            "${place.name} becomes a place to try again. Its visit date is cleared; ratings, photos and dishes stay.",
            "Move back")) { vm.toggle(place) })
        if (place.boardX != null) add(SheetAction("Reset board position", RESET_POSITION) { vm.resetPosition(place) })
        add(SheetAction("Delete place", Ask("Delete ${place.name}?",
            "Both ratings, all dishes, comments and photos will be removed from your shared logbook.", "Delete")) {
            vm.delete(place)
        })
    } }
    val photoActions = remember(vm, addPhotos) { PhotoActions(addPhotos, vm::patchPhoto, vm::deletePhoto) }
    val summary = remember(place.kindLabel, place.area, place.city) {
        listOfNotNull(place.kindLabel, place.area, place.city).joinToString(" · ")
    }
    ScrapbookSheet(place.name, state.error, vm::dismiss, actions, !state.busy, footer = { UploadProgress(vm.uploadProgress) }) {
        Column {
            Text(summary, style = Small)
            Text("saved by ${place.addedByName}", style = handStyleFor(place.addedBy), color = inkFor(place.addedBy))
        }
        Filmstrip(place.photos, vm, state.busy, photoActions, place.items, place.picture(thumb = false)) { lightbox = it }
        if (visited) {
            val stamp = remember(place.visitedAt) {
                listOfNotNull("VISITED", stampDate(place.visitedAt, year = true)).joinToString(" · ")
            }
            DateStamp(stamp)
        } else {
            BigButton("We went!", !state.busy) { vm.toggle(place) }
        }
        if (visited || place.ratingAyush != null || place.ratingAmrita != null) {
            RatingRows(place.ratingAyush, place.ratingAmrita, place.ratingAvg, vm.amrita, state.busy, stars = false) {
                vm.rate(place, it)
            }
        }
        PlaceLinks(place)
        place.notes?.let { Text(it, style = Hand) }
        Receipt(place, vm, state.busy) { lightbox = it }
        Comments(place.comments, vm.amrita, state.busy, { body, done -> vm.comment(place, body, done) }) {
            vm.deleteComment(place, it)
        }
    }
    lightbox?.let { id ->
        val index = place.photos.indexOfFirst { it.id == id }
        if (index >= 0) Lightbox(place.photos, index, vm) { lightbox = null }
    }
}

/**
 * The upload line under a sheet. It collects progress itself, so each percent recomposes only this line rather than
 * the whole sheet with its filmstrip, receipt and comments.
 */
@Composable
internal fun UploadProgress(flow: StateFlow<String?>) {
    val progress by flow.collectAsState()
    progress?.let { Text(it, color = Forest, style = Typewriter, modifier = Modifier.padding(8.dp)) }
}

internal val RESET_POSITION = Ask("Reset board position?", "The card goes back to its automatic spot on the canvas.", "Reset")

/** The one thing to do with a wish: tick it off. */
@Composable
internal fun BigButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    PaperButton(label, onClick, Modifier.fillMaxWidth().heightIn(min = 48.dp), Forest, CardPaper, enabled,
        Heading.copy(fontSize = 17.sp))
}

@Composable
internal fun ConfirmDelete(title: String, message: String, dismiss: () -> Unit, delete: () -> Unit) =
    Confirm(title, message, "Delete", dismiss, delete)

@Composable
internal fun Confirm(title: String, message: String, button: String, dismiss: () -> Unit, confirmed: () -> Unit) {
    AlertDialog(onDismissRequest = dismiss, title = { Text(title, style = Heading) }, text = { Text(message) },
        confirmButton = { PaperButton(button, { dismiss(); confirmed() }, fill = Tomato, color = CardPaper) },
        dismissButton = { PaperButton("Cancel", dismiss) })
}

internal val TornEdge = GenericShape { size, _ ->
    val teeth = (size.width / 24f).roundToInt().coerceAtLeast(1)
    val step = size.width / teeth
    moveTo(0f, 0f)
    repeat(teeth) { i ->
        lineTo((i + .5f) * step, step * .45f)
        lineTo((i + 1) * step, 0f)
    }
    lineTo(size.width, size.height)
    repeat(teeth) { i ->
        lineTo(size.width - (i + .5f) * step, size.height - step * .45f)
        lineTo(size.width - (i + 1) * step, size.height)
    }
    close()
}

@Composable
private fun Receipt(place: Place, vm: PlacesViewModel, busy: Boolean, open: (Long) -> Unit) {
    var deleting by remember { mutableStateOf<PlaceItem?>(null) }
    // Each dish's first tagged photo, found once per photo list instead of a scan per row per recomposition.
    val photoFor = remember(place.photos) { firstPhotoByItem(place.photos) }
    val header = remember(place.id, place.visitedAt) {
        "TABLE 02  /  #${place.id.toString().padStart(4, '0')}  /  ${stampDate(place.visitedAt, year = true) ?: "OPEN"}"
    }
    Column(Modifier.fillMaxWidth().shadow(3.dp, TornEdge).background(CardPaper)
        .padding(horizontal = 12.dp, vertical = 20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("WHAT WE HAD", Modifier.align(Alignment.CenterHorizontally), style = Typewriter,
            fontSize = 16.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
        Text(header, Modifier.align(Alignment.CenterHorizontally), color = Sepia, style = Typewriter)
        Perforation()
        place.items.forEach { item ->
            key(item.id) { Row(verticalAlignment = Alignment.CenterVertically) {
                val photo = photoFor[item.id]
                if (photo != null) CardPicture(vm, photo.thumbUrl, ReceiptThumb, Modifier.padding(end = 6.dp).size(42.dp)
                    .clickable { open(photo.id) }, "View ${item.name}")
                Row(Modifier.weight(1f).clickable(enabled = !busy, role = Role.Button,
                    onClickLabel = "Change verdict") { vm.verdict(place, item) }.heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(item.name, style = Typewriter, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        Text(listOfNotNull(item.addedByName, item.note).joinToString(" · "),
                            style = handStyleFor(item.addedBy), color = inkFor(item.addedBy))
                    }
                    val (label, ink) = when (item.verdict) {
                        Verdict.Loved -> "♥ LOVED" to Tomato
                        Verdict.Good -> "✓ GOOD" to Forest
                        Verdict.Meh -> "〰 MEH" to Sepia
                        Verdict.Skip -> "✕ SKIP" to Ink
                        null -> "RATE" to Sepia
                    }
                    Text(label, style = Typewriter, fontWeight = FontWeight.Bold, color = ink)
                }
                IconButton(onClick = { deleting = item }, enabled = !busy, modifier = Modifier.size(38.dp)) {
                    Icon(Icons.Rounded.Delete, "Delete ${item.name}", Modifier.size(18.dp), tint = Sepia)
                }
            } }
        }
        if (place.items.isNotEmpty()) {
            Text("Tap a dish to change its verdict", style = Small, color = Sepia)
            Perforation()
        }
        DishComposer(busy) { dish, done -> vm.addItem(place, dish, done) }
    }
    deleting?.let { item ->
        ConfirmDelete("Delete ${item.name}?", "Linked photos will stay, without the dish tag.",
            { deleting = null }, { vm.deleteItem(place, item) })
    }
}

/** Each dish's first tagged photo; untagged photos are left out. */
internal fun firstPhotoByItem(photos: List<PlacePhoto>): Map<Long, PlacePhoto> = buildMap {
    for (photo in photos) photo.itemId?.let { if (it !in this) put(it, photo) }
}

/** The new-dish line. Its draft lives here, so typing a dish recomposes this row rather than the whole receipt. */
@Composable
private fun DishComposer(busy: Boolean, add: (dish: String, done: () -> Unit) -> Unit) {
    var dish by rememberSaveable { mutableStateOf("") }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        PaperField(dish, { dish = it }, Modifier.weight(1f), "Dish or drink", !busy)
        PaperButton("Add", { add(dish) { dish = "" } }, fill = Ink, color = Paper, enabled = dish.isNotBlank() && !busy)
    }
}
