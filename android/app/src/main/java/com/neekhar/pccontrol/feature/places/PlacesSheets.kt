@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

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
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
internal fun ScrapbookSheet(
    title: String,
    error: String?,
    dismiss: () -> Unit,
    delete: (() -> Unit)? = null,
    canDelete: Boolean = true,
    footer: @Composable (close: () -> Unit) -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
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
                if (delete != null) IconButton(onClick = delete, enabled = canDelete) {
                    Icon(Icons.Rounded.DeleteOutline, "Delete $title", tint = Sepia)
                }
                IconButton(onClick = close) { Icon(Icons.Rounded.Close, "Close") }
            }
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
            error?.let { Text(it, style = Small, color = Tomato) }
            footer(close)
        }
    }
}

@Composable
internal fun EditorSheet(editor: PlaceEditor, state: PlacesState, vm: PlacesViewModel) {
    val f = editor.fields
    val editing = editor.original != null
    var showCalendar by rememberSaveable { mutableStateOf(false) }
    ScrapbookSheet(if (editing) "Edit place" else "Add place", state.error, vm::dismiss, footer = { close ->
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PaperButton("Cancel", close, enabled = !state.busy)
            PaperButton(if (editing) "Save changes" else "Save place", vm::save, Modifier.weight(1f),
                Forest, CardPaper, !state.busy && !editor.resolving && !f.name.isNullOrBlank())
        }
    }) {
        if (!editing) PaperField(editor.input, { vm.input(it) }, Modifier.fillMaxWidth(),
            "Paste a Reel or Maps link, or type a name", !state.busy)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            PlaceStatus.entries.forEach { status ->
                val active = status == f.status
                PaperButton(status.label, { vm.change(f.copy(status = status)) }, Modifier.weight(1f),
                    if (active) Ink else Kraft, if (active) Paper else Ink, !state.busy)
            }
        }
        if (editor.resolving) {
            Text("Looking up this place…", style = Hand)
        } else {
            editor.hint?.let { Text(it, style = Small, maxLines = 3, color = Sepia) }
            if (editing || editor.hasLink) Field("Place name", f.name, !state.busy) { vm.change(f.copy(name = it)) }
            ChoiceMenu("Category", f.category, state.meta?.categories.orEmpty().map { it.id to it.label },
                allowAll = false, enabled = !state.busy) { vm.change(f.copy(category = it)) }
            if (f.status == PlaceStatus.Visited) {
                PaperButton("Visited · ${f.visitedAt ?: "Today"}", { showCalendar = true }, enabled = !state.busy)
            }
            Field("Area", f.area, !state.busy) { vm.change(f.copy(area = it)) }
            Field("City", f.city, !state.busy) { vm.change(f.copy(city = it)) }
            Field("Google Maps link", f.mapsUrl, !state.busy) { vm.change(f.copy(mapsUrl = it)) }
            Field("Instagram link", f.instagramUrl, !state.busy) { vm.change(f.copy(instagramUrl = it)) }
            Field("Notes", f.notes, !state.busy, lines = 3) { vm.change(f.copy(notes = it)) }
        }
    }
    if (showCalendar) DateDialog(f.visitedAt, { showCalendar = false }) { vm.change(f.copy(visitedAt = it)) }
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
    var confirm by remember { mutableStateOf(false) }
    var lightbox by rememberSaveable { mutableStateOf<Long?>(null) }
    val progress by vm.uploadProgress.collectAsState()
    ScrapbookSheet(place.name, state.error, vm::dismiss, delete = { confirm = true }, canDelete = !state.busy, footer = {
        progress?.let { Text(it, color = Forest, style = Typewriter, modifier = Modifier.padding(8.dp)) }
    }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(listOfNotNull(place.categoryLabel, place.area, place.city).joinToString(" · "), style = Small)
                Text("saved by ${place.addedByName}", style = handStyleFor(place.addedBy), color = inkFor(place.addedBy))
            }
            Pin(place, vm, state.busy)
        }
        Filmstrip(place, vm, state.busy, addPhotos) { lightbox = it }
        Text(listOfNotNull(place.status.label, place.visitedAt).joinToString(" · ").uppercase(),
            style = Typewriter, color = Tomato)
        place.notes?.let { Text(it, style = Hand) }
        Ratings(place, vm, state.busy)
        PlaceLinks(place)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            PaperButton(if (place.status == PlaceStatus.Visited) "Want to go" else "We went!",
                { vm.toggle(place) }, fill = Forest, color = CardPaper, enabled = !state.busy)
            if (place.boardX != null && place.boardY != null) {
                PaperButton("Reset board position", { vm.move(place.id, PlacePatch(null, null)) }, enabled = !state.busy)
            }
            PaperButton("Edit details & links", { vm.edit(place) }, enabled = !state.busy)
        }
        Receipt(place, vm, state.busy) { lightbox = it }
        Comments(place.comments, vm.amrita, state.busy, { body, done -> vm.comment(place, body, done) }) {
            vm.deleteComment(place, it)
        }
        PaperButton("Delete place", { confirm = true }, Modifier.fillMaxWidth(), color = Tomato, enabled = !state.busy)
    }
    lightbox?.let { id ->
        val index = place.photos.indexOfFirst { it.id == id }
        if (index >= 0) Lightbox(place.photos, index, vm) { lightbox = null }
    }
    if (confirm) ConfirmDelete("Delete ${place.name}?",
        "Both ratings, all dishes, comments and photos will be removed from your shared logbook.",
        { confirm = false }, { vm.delete(place) })
}

@Composable
internal fun ConfirmDelete(title: String, message: String, dismiss: () -> Unit, delete: () -> Unit) {
    AlertDialog(onDismissRequest = dismiss, title = { Text(title, style = Heading) }, text = { Text(message) },
        confirmButton = { PaperButton("Delete", { dismiss(); delete() }, fill = Tomato, color = CardPaper) },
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
    var dish by rememberSaveable { mutableStateOf("") }
    var deleting by remember { mutableStateOf<PlaceItem?>(null) }
    Column(Modifier.fillMaxWidth().shadow(3.dp, TornEdge).background(CardPaper)
        .padding(horizontal = 12.dp, vertical = 20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("WHAT WE HAD", Modifier.align(Alignment.CenterHorizontally), style = Typewriter,
            fontSize = 16.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
        Text("TABLE 02  /  #${place.id.toString().padStart(4, '0')}  /  ${place.visitedAt ?: "OPEN"}",
            Modifier.align(Alignment.CenterHorizontally), color = Sepia, style = Typewriter)
        Perforation()
        place.items.forEach { item ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                val photo = place.photos.firstOrNull { it.itemId == item.id }
                if (photo != null) Picture(vm, photo.thumbUrl, Modifier.padding(end = 6.dp).size(42.dp)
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
            }
        }
        if (place.items.isNotEmpty()) {
            Text("Tap a dish to change its verdict", style = Small, color = Sepia)
            Perforation()
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            PaperField(dish, { dish = it }, Modifier.weight(1f), "Dish or drink", !busy)
            PaperButton("Add", { vm.addItem(place, dish) { dish = "" } },
                fill = Ink, color = Paper, enabled = dish.isNotBlank() && !busy)
        }
    }
    deleting?.let { item ->
        ConfirmDelete("Delete ${item.name}?", "Linked photos will stay, without the dish tag.",
            { deleting = null }, { vm.deleteItem(place, item) })
    }
}
