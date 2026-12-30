package com.neekhar.pccontrol.feature.places

import com.neekhar.pccontrol.core.network.PcApiClient
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class TripsModelsTest {
    private val json = PcApiClient.DefaultJson

    private fun trip(id: Long, status: TripStatus = TripStatus.Planned, start: String? = null, pinned: Boolean = false) =
        Trip(id = id, title = "Trip $id", status = status, startDate = start, pinned = pinned, addedBy = "ayush",
            addedByName = "Ayush", createdAt = id, updatedAt = id)

    @Test
    fun decodesATripWithTicketsAndAnAttachment() {
        val body = """
            {"trip": {"id": 7, "title": "Udaipur", "status": "upcoming", "start_date": "2026-12-20",
             "end_date": "2026-12-24", "hidden_from_partner": true, "added_by": "ayush", "added_by_name": "Ayush",
             "created_at": 1, "updated_at": 2, "tickets_total": 1250.5, "status_label": "Upcoming",
             "photos": [{"id": 3, "trip_id": 7, "url": "/pc/api/trips/7/photos/3", "thumb_url": "/pc/api/trips/7/photos/3?thumb=1",
               "uploaded_by": "amrita", "uploaded_by_name": "Amrita", "is_cover": true, "position": 0, "created_at": 1}],
             "tickets": [{"id": 1, "trip_id": 7, "type": "train", "type_label": "Train", "title": "12965",
               "confirmation": "PNR 42", "starts_at": "2026-12-20T06:15", "price": 1250.5,
               "file": {"url": "/pc/api/trips/7/tickets/1/file?v=ab", "name": "e.pdf", "mime": "application/pdf", "size": 9},
               "added_by": "ayush", "added_by_name": "Ayush", "created_at": 1, "updated_at": 1}]}}
        """.trimIndent()
        val trip = json.decodeFromString<TripResponse>(body).trip
        assertTrue(trip.hiddenFromPartner)
        assertEquals(TripStatus.Upcoming, trip.status)
        assertEquals(3L, trip.cover?.id)
        val ticket = trip.tickets.single()
        assertEquals(TicketType.Train, ticket.type)
        assertTrue(ticket.file!!.isPdf)
        assertEquals("PNR 42", ticket.confirmation)
    }

    @Test
    fun requestsOmitWhatDidNotChange() {
        val original = trip(1, start = "2026-12-20").copy(hiddenFromPartner = true, destination = "Rajasthan")
        val editor = TripEditor.of(original)
        assertEquals(TripRequest(), editor.request())
        val edited = editor.copy(fields = editor.fields.copy(destination = "", hiddenFromPartner = false))
        assertEquals(TripRequest(destination = "", hiddenFromPartner = false), edited.request())
        val encoded = json.encodeToString(TripRequest(hiddenFromPartner = true, startDate = "2026-12-20"))
        assertTrue(encoded.contains("\"hidden_from_partner\":true"))
        assertTrue(encoded.contains("\"start_date\":\"2026-12-20\""))
    }

    @Test
    fun datesMustRunForwards() {
        assertTrue(TripEditor(fields = TripRequest(startDate = "2026-05-01", endDate = "2026-05-04")).datesValid)
        assertFalse(TripEditor(fields = TripRequest(startDate = "2026-05-04", endDate = "2026-05-01")).datesValid)
        assertTrue(TripEditor(fields = TripRequest(startDate = "2026-05-04", endDate = "")).datesValid)
    }

    @Test
    fun ticketPricesAreNumbersOrNothing() {
        assertTrue(TicketEditor(1, fields = TicketRequest(price = "₹1,250.50")).priceValid)
        assertTrue(TicketEditor(1, fields = TicketRequest(price = " ")).priceValid)
        assertFalse(TicketEditor(1, fields = TicketRequest(price = "lots")).priceValid)
        assertFalse(TicketEditor(1, fields = TicketRequest(price = "-4")).priceValid)
        val fresh = TicketEditor(1, fields = TicketRequest(type = "flight", title = " 6E 123 ", price = "₹4,500", notes = ""))
        assertEquals(TicketRequest(type = "flight", title = "6E 123", price = "4500"), fresh.request())
    }

    @Test
    fun comingTripsComeFirstSoonestFirst() {
        val rows = listOf(
            trip(1, TripStatus.Completed, "2025-01-01"), trip(2, TripStatus.Completed, "2026-01-01"),
            trip(3, TripStatus.Upcoming, "2026-09-01"), trip(4, TripStatus.Planned, null),
            trip(5, TripStatus.Upcoming, "2026-08-01"), trip(6, TripStatus.Completed, null, pinned = true),
        ).sortedWith(tripOrder)
        assertEquals(listOf(6L, 5L, 3L, 4L, 2L, 1L), rows.map { it.id })
    }

    @Test
    fun datesReadLikeAStamp() {
        val today = LocalDate.of(2026, 6, 1)
        assertEquals("20 – 24 DEC", tripDates("2026-12-20", "2026-12-24", today))
        assertEquals("28 DEC – 2 JAN 2027", tripDates("2026-12-28", "2027-01-02", today))
        assertEquals("20 DEC 2027", tripDates("2027-12-20", null, today))
        assertEquals("", tripDates(null, null, today))
        assertNull(ticketWhen(null))
        assertEquals("₹1,250.50", rupees(1250.5))
        assertEquals("₹3,056.30", rupees(3056.3))
        // Below a lakh: the JVM's java.text has no secondary grouping (₹125,000), Android's ICU does (₹1,25,000).
        assertEquals("₹12,500", rupees(12500.0))
        assertEquals("₹0.90", rupees(0.9))
        assertEquals("1250", plainPrice(1250.0))
    }

    @Test
    fun aParsedTicketFillsTheForm() {
        val body = """{"fields": {"type": "train", "title": "26655 Mao Vandebharat · YPR → UD", "confirmation": "1013750283",
            "starts_at": "2027-02-25", "price": 3056.3, "notes": "Class: AC Chair Car (CC)"}, "matched": true}"""
        val parsed = json.decodeFromString<ParsedTicket>(body)
        assertTrue(parsed.matched)
        val fresh = TicketRequest(type = TicketType.Flight.wire).filledFrom(parsed.fields, overwrite = true)
        assertEquals(TicketRequest(type = "train", title = "26655 Mao Vandebharat · YPR → UD", confirmation = "1013750283",
            startsAt = "2027-02-25", price = "3056.3", notes = "Class: AC Chair Car (CC)"), fresh)
        val typed = TicketRequest(type = "bus", title = "Our train", confirmation = "")
            .filledFrom(parsed.fields, overwrite = false)
        assertEquals("bus", typed.type)
        assertEquals("Our train", typed.title)
        assertEquals("1013750283", typed.confirmation)
        assertEquals(ParsedTicket(), json.decodeFromString<ParsedTicket>("""{"fields": {}, "matched": false}"""))
        assertEquals("other", TicketRequest(type = "other").filledFrom(ParsedTicketFields(type = "ferry"), true).type)
    }

    @Test
    fun passesWithACoverSitOnTheirOwnSide() {
        val photo = json.decodeFromString<PlacePhoto>("""{"id": 3, "url": "/pc/api/trips/7/photos/3",
            "thumb_url": "/pc/api/trips/7/photos/3?thumb=1", "uploaded_by": "amrita", "uploaded_by_name": "Amrita",
            "is_cover": true, "position": 0, "created_at": 1}""")
        assertEquals(Lattice.Stub, trip(1).lattice)
        assertEquals(Lattice.Boarding, trip(1).copy(photos = listOf(photo)).lattice)
    }

    @Test
    fun searchLooksInsideTickets() {
        val t = trip(1).copy(tickets = listOf(Ticket(1, 1, TicketType.Flight, "Indigo 6E 123", addedBy = "ayush",
            addedByName = "Ayush", createdAt = 1, updatedAt = 1)))
        assertTrue(t.matches(TripsFilters(query = "6e 123")))
        assertFalse(t.matches(TripsFilters(query = "train")))
        assertFalse(t.matches(TripsFilters(addedBy = "amrita")))
        assertEquals(ScrapbookBoard.TRIPS, ScrapbookBoard.of("trips"))
    }

    private fun ticket(id: Long, type: TicketType, title: String, confirmation: String? = null) =
        Ticket(id, 1, type, title, confirmation, addedBy = "ayush", addedByName = "Ayush", createdAt = 1, updatedAt = 1)

    @Test
    fun aStayTicketForTheSameBookingReplacesTheStayBlock() {
        val train = ticket(1, TicketType.Train, "Matsyagandha Express", "1013750283")
        val stay = ticket(2, TicketType.Stay, "Sea Breeze Homestay, Malpe")
        val base = trip(1).copy(tickets = listOf(train, stay))
        assertNull(base.stayTicket)
        assertEquals(stay, base.copy(stayName = "Sea Breeze Homestay").stayTicket)
        val confirmedStay = stay.copy(confirmation = "HM4X2")
        assertEquals(confirmedStay, base.copy(stayConfirmation = "hm-4x2", tickets = listOf(train, confirmedStay)).stayTicket)
        assertNull(base.copy(stayName = "Taj Gateway").stayTicket)
        // Only stay tickets count, even when a train happens to share the code.
        assertNull(base.copy(stayConfirmation = "1013750283").stayTicket)
        assertEquals("PNR 1013750283", train.code)
        assertEquals("CONF. HM4X2", stay.copy(confirmation = "HM4X2").code)
        assertNull(stay.code)
    }

    @Test
    fun itinerarySplitsParagraphsAndPicksOutTheDays() {
        val blocks = itinerary("Thu Feb 25: Reach Udupi, Krishna temple\nEvening at Malpe\n\n\nDay 2 – St Mary's Island\r\n\nSunset: Kapu beach")
        assertEquals(3, blocks.size)
        assertEquals(ItineraryLine("Thu Feb 25:", "Reach Udupi, Krishna temple"), blocks[0][0])
        assertEquals(ItineraryLine(null, "Evening at Malpe"), blocks[0][1])
        assertEquals(ItineraryLine("Day 2 –", "St Mary's Island"), blocks[1][0])
        assertEquals(ItineraryLine(null, "Sunset: Kapu beach"), blocks[2][0])
        assertEquals(ItineraryLine("25 February:", "Home"), itinerary("25 February: Home")[0][0])
        assertTrue(itinerary("  \n ").isEmpty())
    }
}
