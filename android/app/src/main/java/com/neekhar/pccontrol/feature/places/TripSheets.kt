@file:OptIn(ExperimentalLayoutApi::class)

package com.neekhar.pccontrol.feature.places

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.neekhar.pccontrol.core.network.ApiResult
import kotlinx.coroutines.launch
import java.io.File

private val StatusChoices by lazy { TripStatus.entries.map { it.wire to it.label } }
private val AttachTypes = arrayOf("application/pdf", "image/jpeg", "image/png", "image/webp")
private val TimeRe = Regex("""\d{2}:\d{2}""")

@Composable
internal fun TripSheet(trip: Trip, state: TripsState, vm: TripsViewModel, addPhotos: () -> Unit) {
    var lightbox by rememberSaveable { mutableStateOf<Long?>(null) }
    var attaching by remember { mutableStateOf<Ticket?>(null) }
    val busy = state.busy
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val ticket = attaching
        attaching = null
        if (uri != null && ticket != null) vm.attach(context, ticket, uri)
    }
    val attach: (Ticket) -> Unit = { ticket ->
        attaching = ticket
        picker.launch(AttachTypes)
    }
    val openFile: (Ticket) -> Unit = { ticket ->
        scope.launch {
            when (val result = vm.download(context.applicationContext, ticket)) {
                is ApiResult.Success -> openAttachment(context, result.data, ticket.file?.mime)?.let(vm::showError)
                is ApiResult.Error -> vm.showError(result.message)
            }
        }
    }
    val actions = remember(trip, vm) { buildList {
        add(SheetAction("Edit details") { vm.edit(trip) })
        add(SheetAction("Add a ticket or booking") { vm.addTicket(trip) })
        add(SheetAction(if (trip.pinned) "Unpin" else "Pin to the top") { vm.pin(trip) })
        // Ayush only: the server never sends a hidden trip to Amrita, so she never sees this either way.
        if (vm.admin) {
            if (trip.hiddenFromPartner) add(SheetAction("Show to Amrita") { vm.setHidden(trip, false) })
            else add(SheetAction("Hide from Amrita (Surprise)") { vm.setHidden(trip, true) })
        }
        if (trip.boardX != null) add(SheetAction("Reset board position", RESET_POSITION) { vm.resetPosition(trip) })
        add(SheetAction("Delete trip", Ask("Delete ${trip.title}?",
            "Its tickets, attachments, photos, ratings and comments will be removed from your shared scrapbook.",
            "Delete")) { vm.delete(trip) })
    } }
    val photoActions = remember(trip, vm, addPhotos) {
        PhotoActions(addPhotos, { photo, body -> vm.patchPhoto(trip, photo, body) }) { vm.deletePhoto(trip, it) }
    }
    val heading = remember(trip.destination, trip.startDate, trip.endDate) {
        listOfNotNull(trip.destination, trip.dates.takeIf { it.isNotEmpty() }).joinToString(" · ")
    }
    ScrapbookSheet(trip.title, state.error, vm::dismiss, actions, !busy, footer = { UploadProgress(vm.uploadProgress) }) {
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            if (heading.isNotEmpty() || trip.hiddenFromPartner) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (heading.isNotEmpty()) {
                        Text(heading, Modifier.weight(1f, fill = false), style = Small, fontWeight = FontWeight.Bold)
                    }
                    if (trip.hiddenFromPartner) HiddenChip()
                }
            }
            Text("planned by ${trip.addedByName}", style = handStyleFor(trip.addedBy), color = inkFor(trip.addedBy))
        }
        Chips(StatusChoices, trip.status.wire, !busy) { wire ->
            TripStatus.entries.firstOrNull { it.wire == wire }?.let { vm.setStatus(trip, it) }
        }
        Filmstrip(trip.photos, vm, busy, photoActions) { lightbox = it }
        val stayTicket = remember(trip) { trip.stayTicket }
        if (stayTicket == null) StayCard(trip, busy) { vm.edit(trip) }
        Tickets(trip, stayTicket, busy, vm, attach, openFile)
        if (trip.status == TripStatus.Completed || trip.ratingAyush != null || trip.ratingAmrita != null) {
            RatingRows(trip.ratingAyush, trip.ratingAmrita, trip.ratingAvg, vm.amrita, busy, stars = false) { vm.rate(trip, it) }
        }
        trip.notes?.takeIf { it.isNotBlank() }?.let { Itinerary(it) }
        Spacer(Modifier.height(4.dp))
        Comments(trip.comments, vm.amrita, busy, { body, sent -> vm.comment(trip, body, sent) }) { vm.deleteComment(trip, it) }
    }
    lightbox?.let { id ->
        val index = trip.photos.indexOfFirst { it.id == id }
        if (index >= 0) Lightbox(trip.photos, index, vm) { lightbox = null }
    }
}

/** A quiet typewritten section label on a hairline, with room above it so each part of the trip can breathe. */
@Composable
private fun SectionRule(label: String, trailing: String? = null) {
    Row(Modifier.padding(top = 14.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(label, style = Typewriter, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp, color = Sepia)
        HorizontalDivider(Modifier.weight(1f), color = Rule)
        trailing?.let { Text(it, style = Typewriter, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Sepia) }
    }
}

private val StubShape = RoundedCornerShape(12.dp)

/** The paper every ticket (and the stay) is printed on: warm card, a hairline edge, room on all sides. */
@Composable
private fun Stub(onClick: () -> Unit, enabled: Boolean, label: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().clip(StubShape).background(CardPaper).border(1.dp, Rule, StubShape)
        .clickable(enabled = enabled, role = Role.Button, onClickLabel = label, onClick = onClick)
        .padding(start = 16.dp, end = 6.dp, top = 14.dp, bottom = 14.dp), content = content)
}

/** Stamp, kind and when on the left; the price and the ⋮ on the right. */
@Composable
private fun StubHead(type: TicketType, tilt: Float, schedule: String?, price: String?, menu: @Composable () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        TravelStamp(type, tilt = tilt)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(type.label.uppercase(), style = Typewriter, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                letterSpacing = 2.sp, color = stampTint(type), maxLines = 1)
            schedule?.let { Text(it, style = Typewriter, color = Sepia, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
        price?.let { Text(it, style = Typewriter, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1) }
        menu()
    }
}

/** Below a perforation: the code to show at the counter, and the file or booking one tap away. */
@Composable
private fun StubFoot(code: String?, links: @Composable RowScope.() -> Unit) {
    Column(Modifier.padding(end = 10.dp)) {
        Perforation()
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(code.orEmpty(), Modifier.weight(1f), style = Typewriter, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                letterSpacing = 1.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            links()
        }
    }
}

/** Notes in soft sans, two lines until tapped open. */
@Composable
private fun StubNotes(notes: String) {
    var open by rememberSaveable(notes) { mutableStateOf(false) }
    var clipped by remember(notes) { mutableStateOf(false) }
    Column(Modifier.padding(end = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(notes, style = Small, fontSize = 13.5.sp, lineHeight = 20.sp, color = Ink.copy(alpha = .72f),
            maxLines = if (open) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis,
            onTextLayout = { if (!open) clipped = it.hasVisualOverflow })
        if (clipped || open) {
            Text(if (open) "Less" else "More", Modifier.clip(RoundedCornerShape(4.dp))
                .clickable(role = Role.Button) { open = !open }.padding(vertical = 2.dp),
                style = Typewriter, fontWeight = FontWeight.Bold, color = Sepia)
        }
    }
}

/** The day-by-day plan on a warm inset page: soft ink, generous leading, days in bold, a pause between paragraphs. */
@Composable
private fun Itinerary(notes: String) {
    val blocks = remember(notes) { itinerary(notes) }
    if (blocks.isEmpty()) return
    SectionRule("ITINERARY & NOTES")
    val soft = Ink.copy(alpha = .8f)
    val day = SpanStyle(fontFamily = Heading.fontFamily, fontWeight = FontWeight.Bold, color = Ink)
    Column(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 8.dp).clip(StubShape).background(Kraft.copy(alpha = .32f))
        .padding(horizontal = 18.dp, vertical = 18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        blocks.forEach { lines ->
            Text(buildAnnotatedString {
                lines.forEachIndexed { i, line ->
                    if (i > 0) append('\n')
                    line.day?.let {
                        withStyle(day) { append(it) }
                        if (line.text.isNotEmpty()) append(' ')
                    }
                    append(line.text)
                }
            }, style = Body, fontSize = 14.5.sp, lineHeight = 22.5.sp, color = soft)
        }
    }
}

/** A quiet reminder, for Ayush only, that Amrita can't see this trip. Hiding and showing live in the ⋮ menu. */
@Composable
private fun HiddenChip() {
    Text("HIDDEN", Modifier.clip(RoundedCornerShape(4.dp)).background(Mustard.copy(alpha = .16f))
        .padding(horizontal = 6.dp, vertical = 1.dp), style = Typewriter, fontSize = 10.sp, fontWeight = FontWeight.Bold,
        letterSpacing = 1.sp, color = Mustard, maxLines = 1)
}

/** Ayush's switch for a surprise while planning a trip. The server drops hidden trips from Amrita's every response. */
@Composable
private fun SurpriseSwitch(hidden: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
        .background(if (hidden) Mustard.copy(alpha = .16f) else Kraft.copy(alpha = .5f))
        .clickable(enabled = enabled, role = Role.Switch) { change(!hidden) }
        .padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(if (hidden) "Surprise · hidden from Amrita" else "Visible to both of us", style = Small, fontWeight = FontWeight.Bold)
            Text(if (hidden) "Flip it when you're ready to tell her. Tickets stay hidden too."
                else "Turn on to keep this trip a secret for now.", style = Small, color = Sepia)
        }
        Switch(hidden, { change(it) }, enabled = enabled, colors = SwitchDefaults.colors(
            checkedThumbColor = CardPaper, checkedTrackColor = Mustard,
            uncheckedThumbColor = Sepia, uncheckedTrackColor = Kraft, uncheckedBorderColor = Rule,
        ))
    }
}

/** The trip's own stay, printed like a ticket. Hidden when a stay ticket below already holds the same booking. */
@Composable
private fun StayCard(trip: Trip, busy: Boolean, edit: () -> Unit) {
    if (trip.stayName == null && trip.stayConfirmation == null && trip.stayUrl == null) return
    val context = LocalContext.current
    SectionRule("STAY")
    Stub(edit, !busy, "Edit the stay") {
        StubHead(TicketType.Stay, stampTilt(trip.id), null, null) {}
        trip.stayName?.let {
            Spacer(Modifier.height(12.dp))
            Text(it, Modifier.padding(end = 10.dp), style = Heading, fontSize = 18.sp, lineHeight = 24.sp)
        }
        if (trip.stayConfirmation != null || trip.stayUrl != null) {
            Spacer(Modifier.height(6.dp))
            StubFoot(trip.stayConfirmation?.let { "CONF. $it" }) {
                trip.stayUrl?.let { url -> PaperButton("Booking ↗", { context.openLink(url) }, compact = true) }
            }
        }
    }
}

@Composable
private fun Tickets(trip: Trip, stayTicket: Ticket?, busy: Boolean, vm: TripsViewModel, attach: (Ticket) -> Unit,
    open: (Ticket) -> Unit) {
    SectionRule("TICKETS & BOOKINGS", trip.ticketsTotal.takeIf { it > 0 }?.let(::rupees))
    trip.tickets.forEach { ticket ->
        key(ticket.id) {
            TicketStub(ticket, busy, vm, attach, open, booking = trip.stayUrl.takeIf { ticket.id == stayTicket?.id })
        }
    }
    PaperButton(if (trip.tickets.isEmpty()) "+ Add the train, flight or stay" else "+ Add another",
        { vm.addTicket(trip) }, Modifier.fillMaxWidth(), fill = Color.Transparent, color = Sepia, enabled = !busy)
}

/**
 * One ticket, laid out like a boarding-pass stub: a stamp for its kind with the date and price, the full title,
 * two lines of notes, and below a perforation the PNR with the file (or the stay's booking) one tap away.
 * Attaching lives in the ⋮ menu, so a ticket without a file stays clean.
 */
@Composable
private fun TicketStub(ticket: Ticket, busy: Boolean, vm: TripsViewModel, attach: (Ticket) -> Unit, open: (Ticket) -> Unit,
    booking: String? = null) {
    var menu by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    val file = ticket.file
    val context = LocalContext.current
    val schedule = remember(ticket.startsAt) { ticketWhen(ticket.startsAt) }
    val price = remember(ticket.price) { ticket.price?.let(::rupees) }
    Stub({ vm.editTicket(ticket) }, !busy, "Edit ${ticket.title}") {
        StubHead(ticket.type, stampTilt(ticket.id), schedule, price) {
            Box {
                IconButton(onClick = { menu = true }, enabled = !busy) {
                    Icon(Icons.Rounded.MoreVert, "More for ${ticket.title}", tint = Sepia)
                }
                DropdownMenu(menu, { menu = false }, containerColor = CardPaper) {
                    val items = buildList<Pair<String, () -> Unit>> {
                        add("Edit" to { vm.editTicket(ticket) })
                        add((if (file != null) "Replace attachment" else "Attach a PDF or image") to { attach(ticket) })
                        if (file != null) add("Remove attachment" to { vm.detach(ticket) })
                        add("Delete ticket" to { deleting = true })
                    }
                    items.forEach { (label, run) ->
                        DropdownMenuItem(text = { Text(label, style = Typewriter, fontSize = 14.sp) }, onClick = {
                            menu = false
                            run()
                        })
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(ticket.title, Modifier.padding(end = 10.dp), style = Heading, fontSize = 18.sp, lineHeight = 24.sp,
            maxLines = 3, overflow = TextOverflow.Ellipsis)
        ticket.notes?.takeIf { it.isNotBlank() }?.let {
            Spacer(Modifier.height(6.dp))
            StubNotes(it)
        }
        val code = ticket.code
        if (code != null || file != null || booking != null) {
            Spacer(Modifier.height(6.dp))
            StubFoot(code) {
                booking?.let { url -> PaperButton("Booking ↗", { context.openLink(url) }, compact = true) }
                if (file != null) {
                    PaperButton(if (file.isPdf) "PDF ↗" else "Image ↗", { open(ticket) }, fill = Ink, color = Paper,
                        enabled = !busy, compact = true)
                }
            }
        }
    }
    if (deleting) ConfirmDelete("Delete ${ticket.title}?", "The ticket and its attachment will be removed from this trip.",
        { deleting = false }) { vm.deleteTicket(ticket) }
}

/** Hands a downloaded attachment to a viewer app. Returns an error message, or null once it opened. */
private fun openAttachment(context: Context, file: File, mime: String?): String? {
    val uri = runCatching { FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file) }.getOrNull()
        ?: return "Couldn’t open the attachment"
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, mime ?: "application/octet-stream")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    return try {
        context.startActivity(intent)
        null
    } catch (_: ActivityNotFoundException) {
        "No app on this phone can open that file"
    } catch (_: SecurityException) {
        "Couldn’t open the attachment"
    }
}

// ---------------------------------------------------------------- editors

@Composable
internal fun TripEditorSheet(editor: TripEditor, state: TripsState, vm: TripsViewModel) {
    val f = editor.fields
    val editing = editor.original != null
    val enabled = !state.busy
    var picking by rememberSaveable { mutableStateOf<String?>(null) } // "start" or "end"
    val latest = rememberUpdatedState(f)
    val change: ((TripRequest) -> TripRequest) -> Unit = remember(vm) { { edit -> vm.change(edit(latest.value)) } }
    ScrapbookSheet(if (editing) "Edit trip" else "Plan a trip", state.error, vm::dismiss, footer = { close ->
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PaperButton("Cancel", close, enabled = enabled)
            PaperButton(if (state.busy) "Saving…" else if (editing) "Save changes" else "Save trip", vm::save, Modifier.weight(1f),
                Forest, CardPaper, enabled && !f.title.isNullOrBlank() && editor.datesValid)
        }
    }) {
        Field("Where to?", f.title, enabled) { v -> change { it.copy(title = v) } }
        Field("Destination (city, region)", f.destination, enabled) { v -> change { it.copy(destination = v) } }
        Chips(StatusChoices, f.status?.wire, enabled) { wire ->
            TripStatus.entries.firstOrNull { it.wire == wire }?.let { s -> change { it.copy(status = s) } }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            val from = stampDate(f.startDate?.takeIf { it.isNotBlank() }, year = true)
            val to = stampDate(f.endDate?.takeIf { it.isNotBlank() }, year = true)
            PaperButton("From · ${from ?: "Pick"}", { picking = "start" }, Modifier.weight(1f), enabled = enabled)
            PaperButton("To · ${to ?: "Pick"}", { picking = "end" }, Modifier.weight(1f), enabled = enabled)
        }
        if (!f.startDate.isNullOrBlank() || !f.endDate.isNullOrBlank()) {
            PaperButton("Clear dates", { change { it.copy(startDate = "", endDate = "") } }, enabled = enabled, compact = true)
        }
        if (!editor.datesValid) Text("The trip can’t end before it starts.", style = Small, color = Tomato)
        Field("Stay", f.stayName, enabled) { v -> change { it.copy(stayName = v) } }
        Field("Stay confirmation code", f.stayConfirmation, enabled) { v -> change { it.copy(stayConfirmation = v) } }
        Field("Booking link", f.stayUrl, enabled) { v -> change { it.copy(stayUrl = v) } }
        Field("Itinerary & notes", f.notes, enabled, lines = 5) { v -> change { it.copy(notes = v) } }
        if (vm.admin) SurpriseSwitch(f.hiddenFromPartner == true, enabled) { v -> change { it.copy(hiddenFromPartner = v) } }
    }
    picking?.let { which ->
        val start = which == "start"
        DateDialog((if (start) f.startDate else f.endDate)?.takeIf { it.isNotBlank() } ?: f.startDate?.takeIf { it.isNotBlank() },
            { picking = null }) { v -> change { if (start) it.copy(startDate = v) else it.copy(endDate = v) } }
    }
}

@Composable
internal fun TicketEditorSheet(editor: TicketEditor, state: TripsState, vm: TripsViewModel) {
    val f = editor.fields
    val editing = editor.original != null
    val enabled = !state.busy
    var picking by rememberSaveable { mutableStateOf(false) }
    val latest = rememberUpdatedState(f)
    val change: ((TicketRequest) -> TicketRequest) -> Unit = remember(vm) { { edit -> vm.changeTicket(edit(latest.value)) } }
    val day = f.startsAt?.take(10)?.takeIf { it.length == 10 }
    val time = f.startsAt?.substringAfter('T', "").orEmpty()
    val timeValid = time.isEmpty() || TimeRe.matches(time)
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.stageTicketFile(context, uri)
    }
    val staged = editor.file
    ScrapbookSheet(if (editing) "Edit ticket" else "Add a ticket or booking", state.error, vm::dismiss, footer = { close ->
        Column {
            UploadProgress(vm.uploadProgress)
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PaperButton("Cancel", close, enabled = enabled)
                PaperButton(when {
                    state.busy -> "Saving…"
                    editor.reading -> "Reading the ticket…"
                    staged != null -> "Save ticket & file"
                    else -> "Save ticket"
                }, { vm.saveTicket(context) }, Modifier.weight(1f), Forest, CardPaper,
                    enabled && !editor.reading && !f.title.isNullOrBlank() && editor.priceValid && timeValid)
            }
        }
    }) {
        TicketFilePicker(staged, editor.reading, editor.hint, editing && editor.original?.file != null, enabled,
            { picker.launch(AttachTypes) }, vm::unstageTicketFile)
        TicketKinds(f.type, enabled) { v -> change { it.copy(type = v) } }
        Field("Title, e.g. 12965 Udaipur Express", f.title, enabled) { v -> change { it.copy(title = v) } }
        Field("PNR / confirmation code", f.confirmation, enabled) { v -> change { it.copy(confirmation = v) } }
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PaperButton("Date · ${stampDate(day, year = true) ?: "Pick"}", { picking = true }, Modifier.weight(1f),
                enabled = enabled)
            Box(Modifier.width(110.dp)) {
                Field("Time (HH:MM)", time, enabled && day != null) { v ->
                    val t = v.trim().take(5)
                    change { it.copy(startsAt = if (t.isEmpty()) day.orEmpty() else "${day.orEmpty()}T$t") }
                }
            }
        }
        if (day != null) PaperButton("Clear date", { change { it.copy(startsAt = "") } }, enabled = enabled, compact = true)
        if (!timeValid) Text("Write the time as 06:15.", style = Small, color = Tomato)
        Field("Price (₹)", f.price, enabled) { v -> change { it.copy(price = v) } }
        if (!editor.priceValid) Text("The price should be a number, like 1250.", style = Small, color = Tomato)
        Field("Notes: seats, coach, check-in…", f.notes, enabled, lines = 3) { v -> change { it.copy(notes = v) } }
    }
    if (picking) DateDialog(day, { picking = false }) { v ->
        change { it.copy(startsAt = if (time.isEmpty()) v else "${v}T$time") }
    }
}

/**
 * The top of the ticket editor: pick the PDF or a screenshot once. The server reads it to fill in the form, and the same
 * file is attached when the ticket is saved.
 */
@Composable
private fun TicketFilePicker(
    staged: StagedFile?,
    reading: Boolean,
    hint: String?,
    replaces: Boolean,
    enabled: Boolean,
    pick: () -> Unit,
    clear: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Kraft.copy(alpha = .55f))
        .padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (staged == null) {
            PaperButton("Upload ticket (PDF / image) to auto-fill", pick, Modifier.fillMaxWidth(), Ink, Paper, enabled)
            Text(if (replaces) "Picking a file replaces the attachment when you save."
                else "We’ll read the PNR, date and price, and attach the file when you save.", style = Small, color = Sepia)
        } else {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (staged.name.endsWith(".pdf", ignoreCase = true)) "PDF" else "IMG", Modifier
                    .clip(RoundedCornerShape(4.dp)).background(Ink).padding(horizontal = 6.dp, vertical = 2.dp),
                    style = Typewriter, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp, color = Paper)
                Text(staged.name, Modifier.weight(1f), style = Small, fontWeight = FontWeight.Bold, maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
                PaperButton("Change", pick, enabled = enabled && !reading, compact = true)
                PaperButton("Remove", clear, enabled = enabled, compact = true)
            }
            if (reading) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = Tomato, trackColor = Kraft)
                    Text("Reading the ticket…", style = Small, color = Sepia)
                }
            } else {
                hint?.let { Text(it, style = Small, color = Sepia) }
            }
        }
    }
}

/** The kinds of ticket as little stamped chips. One is always chosen. */
@Composable
private fun TicketKinds(value: String?, enabled: Boolean, change: (String) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        TicketType.entries.forEach { type ->
            val active = type.wire == value
            val shape = RoundedCornerShape(18.dp)
            Row(Modifier.clip(shape).background(if (active) stampTint(type).copy(alpha = .18f) else Kraft.copy(alpha = .6f))
                .border(1.dp, if (active) stampTint(type) else Color.Transparent, shape)
                .selectable(active, enabled, Role.RadioButton) { change(type.wire) }
                .heightIn(min = 36.dp).padding(start = 8.dp, end = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TravelGlyph(type, size = 20.dp)
                Text(type.label, style = Small, fontWeight = FontWeight.SemiBold, color = if (enabled) Ink else Sepia)
            }
        }
    }
}
