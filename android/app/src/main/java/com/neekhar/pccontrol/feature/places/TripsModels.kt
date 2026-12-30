package com.neekhar.pccontrol.feature.places

import androidx.compose.runtime.Immutable
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

internal const val TRIPS_PATH = "/pc/api/trips"

@Serializable
enum class TripStatus(val wire: String, val label: String) {
    @SerialName("planned") Planned("planned", "Planned"),
    @SerialName("upcoming") Upcoming("upcoming", "Upcoming"),
    @SerialName("completed") Completed("completed", "Completed"),
}

@Serializable
enum class TicketType(override val wire: String, override val label: String, val code: String) : Facet {
    @SerialName("train") Train("train", "Train", "PNR"),
    @SerialName("flight") Flight("flight", "Flight", "PNR"),
    @SerialName("stay") Stay("stay", "Stay", "CONF."),
    @SerialName("bus") Bus("bus", "Bus", "PNR"),
    @SerialName("activity") Activity("activity", "Activity", "REF."),
    @SerialName("other") Other("other", "Other", "REF."),
}

/** A ticket's attachment, served only to people who can see its trip. */
@Serializable
@Immutable
data class TicketFile(
    val url: String,
    val name: String,
    val mime: String? = null,
    val size: Long = 0,
) {
    val isPdf get() = mime == "application/pdf"
}

@Serializable
@Immutable
data class Ticket(
    val id: Long,
    @SerialName("trip_id") val tripId: Long,
    val type: TicketType = TicketType.Other,
    val title: String,
    val confirmation: String? = null,
    /** `YYYY-MM-DD` or `YYYY-MM-DDTHH:MM`. */
    @SerialName("starts_at") val startsAt: String? = null,
    val price: Double? = null,
    val notes: String? = null,
    val file: TicketFile? = null,
    @SerialName("added_by") val addedBy: String,
    @SerialName("added_by_name") val addedByName: String,
    @SerialName("created_at") val createdAt: Long,
    @SerialName("updated_at") val updatedAt: Long,
) {
    /** "PNR 1013750283", "CONF. HM4X2". */
    val code get() = confirmation?.takeIf { it.isNotBlank() }?.let { "${type.code} $it" }
}

@Serializable
@Immutable
data class Trip(
    override val id: Long,
    val title: String,
    val destination: String? = null,
    val status: TripStatus = TripStatus.Planned,
    @SerialName("start_date") val startDate: String? = null,
    @SerialName("end_date") val endDate: String? = null,
    @SerialName("stay_name") val stayName: String? = null,
    @SerialName("stay_url") val stayUrl: String? = null,
    @SerialName("stay_confirmation") val stayConfirmation: String? = null,
    val notes: String? = null,
    @SerialName("rating_ayush") val ratingAyush: Int? = null,
    @SerialName("rating_amrita") val ratingAmrita: Int? = null,
    @SerialName("rating_avg") val ratingAvg: Double? = null,
    /** A surprise. Only an admin ever receives a trip with this set. */
    @SerialName("hidden_from_partner") val hiddenFromPartner: Boolean = false,
    override val pinned: Boolean = false,
    @SerialName("board_x") override val boardX: Float? = null,
    @SerialName("board_y") override val boardY: Float? = null,
    @SerialName("added_by") val addedBy: String,
    @SerialName("added_by_name") val addedByName: String,
    @SerialName("created_at") val createdAt: Long,
    @SerialName("updated_at") val updatedAt: Long,
    val photos: List<PlacePhoto> = emptyList(),
    val comments: List<Comment> = emptyList(),
    val tickets: List<Ticket> = emptyList(),
    @SerialName("tickets_total") val ticketsTotal: Double = 0.0,
) : BoardCard {
    // Passes with a cover photo are taller, so they get their own side of the canvas (web: `pass` / `stub`).
    override val lattice get() = if (cover != null) Lattice.Boarding else Lattice.Stub

    val cover get() = photos.firstOrNull { it.isCover } ?: photos.firstOrNull()

    val dates get() = tripDates(startDate, endDate)

    /**
     * The stay ticket that already holds this trip's stay, so the sheet doesn't print the same booking twice.
     * Matches on the confirmation code, or on the stay's name appearing in the ticket's title (or the other way round).
     */
    val stayTicket: Ticket? get() {
        val name = squash(stayName)
        val conf = squash(stayConfirmation)
        if (name.isEmpty() && conf.isEmpty()) return null
        return tickets.firstOrNull { t ->
            if (t.type != TicketType.Stay) return@firstOrNull false
            val title = squash(t.title)
            (conf.isNotEmpty() && conf == squash(t.confirmation)) ||
                (name.length >= 3 && title.isNotEmpty() && (name in title || title in name))
        }
    }

    fun rating(amrita: Boolean) = if (amrita) ratingAmrita else ratingAyush

    fun withRating(amrita: Boolean, hearts: Int?): Trip {
        val other = rating(!amrita)
        val average = if (hearts != null && other != null) (hearts + other) / 2.0 else null
        return if (amrita) copy(ratingAmrita = hearts, ratingAvg = average)
        else copy(ratingAyush = hearts, ratingAvg = average)
    }
}

@Serializable
@Immutable
data class TripsResponse(val trips: List<Trip>)

@Serializable
@Immutable
data class TripResponse(val trip: Trip)

@Serializable
@Immutable
data class DeleteTripResponse(val deleted: Long)

// Null fields are omitted by PcApiClient, so an empty string is what clears a text or a date.
@Serializable
@Immutable
data class TripRequest(
    val title: String? = null,
    val destination: String? = null,
    val status: TripStatus? = null,
    @SerialName("start_date") val startDate: String? = null,
    @SerialName("end_date") val endDate: String? = null,
    @SerialName("stay_name") val stayName: String? = null,
    @SerialName("stay_url") val stayUrl: String? = null,
    @SerialName("stay_confirmation") val stayConfirmation: String? = null,
    val notes: String? = null,
    val rating: Int? = null,
    @SerialName("hidden_from_partner") val hiddenFromPartner: Boolean? = null,
    val pinned: Boolean? = null,
)

/** The price travels as text so that an empty string can clear it. */
@Serializable
@Immutable
data class TicketRequest(
    val type: String? = null,
    val title: String? = null,
    val confirmation: String? = null,
    @SerialName("starts_at") val startsAt: String? = null,
    val price: String? = null,
    val notes: String? = null,
)

@Immutable
data class TripsFilters(
    val status: TripStatus? = null, // null shows every trip
    val addedBy: String? = null,
    val query: String = "",
)

// Everything except the status tab, so the tab counts use the same filters.
internal fun Trip.matches(filters: TripsFilters): Boolean {
    if (filters.addedBy != null && addedBy != filters.addedBy) return false
    val query = filters.query.trim().take(120)
    if (query.isEmpty()) return true
    val fields = listOf(title, destination.orEmpty(), notes.orEmpty(), stayName.orEmpty()) +
        tickets.flatMap { listOf(it.title, it.notes.orEmpty()) } + comments.map { it.body }
    return fields.joinToString(" ").contains(query, ignoreCase = true)
}

/** Pinned first; then coming trips soonest first, then undated plans, then past trips newest first. */
internal val tripOrder: Comparator<Trip> = compareByDescending<Trip> { it.pinned }
    .thenBy { it.status == TripStatus.Completed }
    .thenBy { it.startDate == null }
    .thenComparator { a, b ->
        val x = a.startDate.orEmpty()
        val y = b.startDate.orEmpty()
        if (a.status == TripStatus.Completed) y.compareTo(x) else x.compareTo(y)
    }
    .thenByDescending { it.createdAt }
    .thenByDescending { it.id }

@Immutable
data class TripEditor(
    val original: Trip? = null,
    val fields: TripRequest = TripRequest(status = TripStatus.Planned),
) {
    // Do not overwrite a partner's concurrent changes to fields we didn't touch.
    fun request(): TripRequest {
        val f = fields.copy(title = fields.title?.trim())
        val old = original ?: return f
        return TripRequest(
            title = changed(f.title, old.title),
            destination = changed(f.destination, old.destination),
            status = f.status.takeUnless { it == old.status },
            startDate = changed(f.startDate, old.startDate),
            endDate = changed(f.endDate, old.endDate),
            stayName = changed(f.stayName, old.stayName),
            stayUrl = changed(f.stayUrl, old.stayUrl),
            stayConfirmation = changed(f.stayConfirmation, old.stayConfirmation),
            notes = changed(f.notes, old.notes),
            hiddenFromPartner = f.hiddenFromPartner?.takeUnless { it == old.hiddenFromPartner },
        )
    }

    /** The end can't come before the start. */
    val datesValid: Boolean get() {
        val start = fields.startDate?.takeIf { it.isNotBlank() } ?: return true
        val end = fields.endDate?.takeIf { it.isNotBlank() } ?: return true
        return end >= start
    }

    companion object {
        fun of(trip: Trip) = TripEditor(original = trip, fields = TripRequest(
            title = trip.title, destination = trip.destination, status = trip.status, startDate = trip.startDate,
            endDate = trip.endDate, stayName = trip.stayName, stayUrl = trip.stayUrl,
            stayConfirmation = trip.stayConfirmation, notes = trip.notes, hiddenFromPartner = trip.hiddenFromPartner,
        ))
    }
}

/** What `POST /pc/api/trips/parse-ticket` read off a confirmation. Only the fields it found are set. */
@Serializable
@Immutable
data class ParsedTicketFields(
    val type: String? = null,
    val title: String? = null,
    val confirmation: String? = null,
    @SerialName("starts_at") val startsAt: String? = null,
    val price: Double? = null,
    val notes: String? = null,
)

@Serializable
@Immutable
data class ParsedTicket(val fields: ParsedTicketFields = ParsedTicketFields(), val matched: Boolean = false)

/** A PDF or image picked in the ticket editor. It is uploaded right after the ticket is saved. */
@Immutable
data class StagedFile(val uri: String, val name: String)

/**
 * Fills the form from a parsed confirmation. A new ticket takes everything that was read; an existing one only gets
 * its blanks filled, so a re-upload never undoes what someone typed.
 */
internal fun TicketRequest.filledFrom(parsed: ParsedTicketFields, overwrite: Boolean): TicketRequest {
    fun pick(old: String?, new: String?): String? = when {
        new.isNullOrBlank() -> old
        overwrite || old.isNullOrBlank() -> new
        else -> old
    }
    val kind = parsed.type?.takeIf { wire -> TicketType.entries.any { it.wire == wire } }
    return copy(
        type = if (kind != null && overwrite) kind else type,
        title = pick(title, parsed.title),
        confirmation = pick(confirmation, parsed.confirmation),
        startsAt = pick(startsAt, parsed.startsAt),
        price = pick(price, parsed.price?.takeIf { it >= 0 }?.let(::plainPrice)),
        notes = pick(notes, parsed.notes),
    )
}

@Immutable
data class TicketEditor(
    val tripId: Long,
    val original: Ticket? = null,
    val fields: TicketRequest = TicketRequest(type = TicketType.Train.wire),
    /** The attachment to upload on save, picked at the top of the sheet. */
    val file: StagedFile? = null,
    /** The picked file is being read to fill in the form. */
    val reading: Boolean = false,
    /** What the reader made of the file, shown under the picker. */
    val hint: String? = null,
) {
    fun request(): TicketRequest {
        val f = fields.copy(title = fields.title?.trim(), price = fields.price?.trim()?.removePrefix("₹")?.replace(",", "")?.trim())
        val old = original ?: return f.copy(
            confirmation = f.confirmation?.takeIf { it.isNotBlank() }, startsAt = f.startsAt?.takeIf { it.isNotBlank() },
            price = f.price?.takeIf { it.isNotBlank() }, notes = f.notes?.takeIf { it.isNotBlank() },
        )
        return TicketRequest(
            type = changed(f.type, old.type.wire),
            title = changed(f.title, old.title),
            confirmation = changed(f.confirmation, old.confirmation),
            startsAt = changed(f.startsAt, old.startsAt),
            price = changed(f.price, old.price?.let(::plainPrice)),
            notes = changed(f.notes, old.notes),
        )
    }

    /** A price the server will take: empty, or a plain non-negative number. */
    val priceValid: Boolean get() {
        val text = fields.price?.trim()?.takeIf { it.isNotEmpty() } ?: return true
        val value = text.removePrefix("₹").replace(",", "").trim().toDoubleOrNull() ?: return false
        return value >= 0
    }

    companion object {
        fun of(ticket: Ticket) = TicketEditor(ticket.tripId, ticket, TicketRequest(
            type = ticket.type.wire, title = ticket.title, confirmation = ticket.confirmation, startsAt = ticket.startsAt,
            price = ticket.price?.let(::plainPrice), notes = ticket.notes,
        ))
    }
}

/** 1250.0 → "1250", 1250.5 → "1250.5". */
internal fun plainPrice(value: Double): String =
    if (value % 1.0 == 0.0) value.toLong().toString() else value.toString()

private val indianWhole = java.text.NumberFormat.getNumberInstance(Locale("en", "IN")).apply { maximumFractionDigits = 0 }
private val indianPaise = java.text.NumberFormat.getNumberInstance(Locale("en", "IN")).apply {
    minimumFractionDigits = 2
    maximumFractionDigits = 2
}

/** ₹3,056.30 with paise, ₹1,250 for whole rupees. */
internal fun rupees(value: Double): String {
    val paise = Math.round(value * 100)
    return "₹" + if (paise % 100 == 0L) indianWhole.format(paise / 100) else indianPaise.format(paise / 100.0)
}

private val dayMonth = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH)
private val dayMonthYear = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)

/** "20 – 24 DEC", "28 DEC – 2 JAN 2027", or one day; the year only when it isn't this year. */
internal fun tripDates(start: String?, end: String?, today: LocalDate = LocalDate.now()): String {
    val a = start?.let { runCatching { LocalDate.parse(it.take(10)) }.getOrNull() }
    val b = end?.let { runCatching { LocalDate.parse(it.take(10)) }.getOrNull() }
    fun fmt(d: LocalDate, year: Boolean) =
        d.format(if (year && d.year != today.year) dayMonthYear else dayMonth).uppercase(Locale.ENGLISH)
    if (a == null) return b?.let { fmt(it, true) }.orEmpty()
    if (b == null || a == b) return fmt(a, true)
    if (a.year == b.year && a.month == b.month) return "${a.dayOfMonth} – ${fmt(b, true)}"
    return "${fmt(a, a.year != b.year)} – ${fmt(b, true)}"
}

/** "2026-12-20T06:15" → "20 DEC · 06:15". */
internal fun ticketWhen(startsAt: String?): String? {
    if (startsAt.isNullOrBlank()) return null
    val day = tripDates(startsAt.take(10), null)
    val time = startsAt.substringAfter('T', "").take(5)
    return if (time.isEmpty()) day else "$day · $time"
}

private fun squash(text: String?) = text.orEmpty().lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }

/** One line of an itinerary, with its day ("Thu Feb 25:", "Day 2 –") split off so it can be set in bold. */
@Immutable
internal data class ItineraryLine(val day: String?, val text: String)

private val Month = """(?:jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|june?|july?|aug(?:ust)?|sep(?:t|tember)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)\.?"""
private val MonthDay = """(?:\d{1,2}(?:st|nd|rd|th)?\s+$Month|$Month\s+\d{1,2}(?:st|nd|rd|th)?)"""
private val Weekday = """(?:mon(?:day)?|tue(?:s|sday)?|wed(?:nesday)?|thu(?:r|rs|rsday)?|fri(?:day)?|sat(?:urday)?|sun(?:day)?)\.?,?"""
private val DayPrefix = Regex(
    """^((?:day\s*\d{1,2}|$Weekday(?:\s+$MonthDay)?|$MonthDay)(?:\s*:|\s+[–—-](?=\s)))\s*(.*)$""",
    RegexOption.IGNORE_CASE,
)

/** Splits an itinerary into paragraphs at blank lines, and each line into its day prefix (if any) and the rest. */
internal fun itinerary(notes: String?): List<List<ItineraryLine>> =
    notes.orEmpty().replace("\r\n", "\n").split(Regex("""\n\s*\n""")).mapNotNull { block ->
        block.lines().map { it.trimEnd() }.filter { it.isNotBlank() }.map { line ->
            DayPrefix.find(line.trim())?.let { m -> ItineraryLine(m.groupValues[1], m.groupValues[2]) } ?: ItineraryLine(null, line.trim())
        }.takeIf { it.isNotEmpty() }
    }
