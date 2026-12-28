package com.neekhar.pccontrol.feature.places

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.neekhar.pccontrol.core.theme.PcDimens
import com.neekhar.pccontrol.core.theme.PcTheme
import com.neekhar.pccontrol.core.ui.PcBottomSheet
import com.neekhar.pccontrol.core.ui.PcButton
import com.neekhar.pccontrol.core.ui.PcButtonVariant
import com.neekhar.pccontrol.core.ui.PcCompactTextField
import com.neekhar.pccontrol.core.ui.PcConfirmDialog
import com.neekhar.pccontrol.core.ui.PcFilterChip
import com.neekhar.pccontrol.core.ui.PcIconButton
import com.neekhar.pccontrol.core.ui.PcSegmentedControl
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EditorSheet(editor: PlaceEditor, state: PlacesState, vm: PlacesViewModel) {
    val f = editor.fields
    val editing = editor.original != null
    val type = PcTheme.type
    val colors = PcTheme.colors
    var showCalendar by remember { mutableStateOf(false) }
    PcBottomSheet(
        onDismissRequest = vm::dismiss,
        title = if (editing) "Edit place" else "Add place",
    ) {
        Column(
            Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!editing) {
                PcCompactTextField(
                    editor.input, { vm.input(it) }, Modifier.fillMaxWidth(),
                    placeholder = "Paste a Reel or Maps link, or type a name",
                    enabled = !state.busy,
                )
            }
            PcSegmentedControl(
                options = PlaceStatus.entries.map { it.label },
                selectedIndex = PlaceStatus.entries.indexOf(f.status ?: PlaceStatus.Wanted),
                onSelect = { if (!state.busy) vm.change(f.copy(status = PlaceStatus.entries[it])) },
            )
            if (editor.resolving) {
                Text("Looking up this place…", style = type.caption)
            } else {
                editor.hint?.let { Text(it, style = type.caption, maxLines = 3) }
                if (editing || editor.hasLink) {
                    Field("Place name", f.name, !state.busy) { vm.change(f.copy(name = it)) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Bottom) {
                    Column(Modifier.weight(1f)) {
                        Field("Area", f.area, !state.busy) { vm.change(f.copy(area = it)) }
                    }
                    Column {
                        Text("Category", style = type.sectionLabel)
                        ChoiceMenu(
                            "Category", f.category, state.meta?.categories.orEmpty().map { it.id to it.label },
                            allowAll = false,
                        ) { if (!state.busy) vm.change(f.copy(category = it)) }
                    }
                }
                if (f.status == PlaceStatus.Visited) {
                    PcButton(
                        "Visited · ${f.visitedAt ?: "Today"}", { showCalendar = true },
                        variant = PcButtonVariant.Subtle, enabled = !state.busy,
                    )
                }
                Field("City", f.city, !state.busy) { vm.change(f.copy(city = it)) }
                Field("Google Maps link", f.mapsUrl, !state.busy) { vm.change(f.copy(mapsUrl = it)) }
                Field("Instagram link", f.instagramUrl, !state.busy) { vm.change(f.copy(instagramUrl = it)) }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Notes", style = type.sectionLabel)
                    BasicTextField(
                        value = f.notes.orEmpty(), onValueChange = { vm.change(f.copy(notes = it)) },
                        textStyle = type.body.copy(color = colors.text),
                        enabled = !state.busy, cursorBrush = SolidColor(colors.accent), minLines = 3,
                        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Notes" }
                            .background(colors.surfaceRaised, RoundedCornerShape(PcDimens.RadiusMd)).padding(12.dp),
                    )
                }
            }
        }
        state.error?.let { Text(it, style = type.caption, color = colors.bad) }
        Row(
            Modifier.fillMaxWidth().imePadding().padding(top = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            PcButton("Cancel", vm::dismiss, variant = PcButtonVariant.Ghost, enabled = !state.busy)
            PcButton(
                if (editing) "Save changes" else "Save place", vm::save, Modifier.weight(1f),
                enabled = !editor.resolving && !f.name.isNullOrBlank(), busy = state.busy,
            )
        }
    }
    if (showCalendar) {
        val date = f.visitedAt?.let { LocalDate.parse(it) } ?: LocalDate.now()
        val picker = rememberDatePickerState(
            initialSelectedDateMillis = date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
            yearRange = 1990..2200,
        )
        DatePickerDialog(
            onDismissRequest = { showCalendar = false },
            confirmButton = {
                PcButton("Set date", {
                    picker.selectedDateMillis?.let { millis ->
                        val selected = Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate()
                        vm.change(f.copy(visitedAt = selected.toString()))
                    }
                    showCalendar = false
                })
            },
            dismissButton = { PcButton("Cancel", { showCalendar = false }, variant = PcButtonVariant.Ghost) },
        ) { DatePicker(state = picker) }
    }
}

@Composable
private fun Field(label: String, value: String?, enabled: Boolean, change: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = PcTheme.type.sectionLabel)
        PcCompactTextField(
            value.orEmpty(), change, Modifier.fillMaxWidth().semantics { contentDescription = label },
            enabled = enabled,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun DetailSheet(place: Place, state: PlacesState, vm: PlacesViewModel) {
    val type = PcTheme.type
    val colors = PcTheme.colors
    var dish by remember(place.id) { mutableStateOf("") }
    var confirm by remember(place.id) { mutableStateOf(false) }
    PcBottomSheet(onDismissRequest = vm::dismiss) {
        Column(
            Modifier.weight(1f, fill = false).imePadding().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            PlaceHeading(place, vm)
            Text(
                listOfNotNull(place.status.label, place.visitedAt).joinToString(" · "),
                style = type.sectionLabel,
            )
            place.notes?.let { Text(it, style = type.body, color = colors.text) }
            Ratings(place, vm, state.busy)
            PlaceActions(place, vm, state.busy)
            PcButton("Edit details & links", { vm.edit(place) }, Modifier.fillMaxWidth(),
                variant = PcButtonVariant.Subtle, enabled = !state.busy)
            HorizontalDivider(color = colors.hairline)
            Text("Items we had", style = type.collapsedTitle, color = colors.text)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PcCompactTextField(dish, { dish = it }, Modifier.weight(1f), placeholder = "Dish or drink", enabled = !state.busy)
                PcButton("Add", { vm.addItem(place, dish) { dish = "" } }, enabled = dish.isNotBlank() && !state.busy)
            }
            place.items.forEach { item ->
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(item.name, style = type.cardTitle, color = colors.text)
                            Text(listOfNotNull(item.addedByName, item.note).joinToString(" · "), style = type.caption)
                        }
                        PcIconButton(Icons.Rounded.Delete, "Delete ${item.name}", { vm.deleteItem(place, item) },
                            enabled = !state.busy, tint = colors.textDim)
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Verdict.entries.forEach { verdict ->
                            PcFilterChip(
                                verdict.label, verdict == item.verdict,
                                { vm.verdict(place, item, verdict) }, enabled = !state.busy,
                            )
                        }
                    }
                }
            }
            HorizontalDivider(color = colors.hairline)
            PcButton("Delete place", { confirm = true }, Modifier.fillMaxWidth(),
                variant = PcButtonVariant.Danger, enabled = !state.busy)
        }
        state.error?.let { Text(it, style = type.caption, color = colors.bad) }
    }
    if (confirm) {
        PcConfirmDialog(
            title = "Delete ${place.name}?",
            message = "This removes the place, both ratings and all dishes from your shared logbook.",
            confirmLabel = "Delete", confirmVariant = PcButtonVariant.Danger,
            onConfirm = {
                confirm = false
                vm.delete(place)
            },
            onDismiss = { confirm = false },
        )
    }
}
