package com.neekhar.pccontrol.feature.places

import com.neekhar.pccontrol.core.network.PcApiClient
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class ActivitiesModelsTest {
    private val json = PcApiClient.DefaultJson

    private fun idea(
        id: Long,
        kind: AdventureKind = AdventureKind.Out,
        effort: Effort = Effort.Easy,
        duration: TimeNeeded? = null,
    ) = Adventure(
        id = id, title = "Idea $id", status = AdventureStatus.Idea, kind = kind, effort = effort, duration = duration,
        addedBy = "ayush", addedByName = "Ayush", createdAt = 1, updatedAt = 1,
    )

    private val photo = PlacePhoto(3, uploadedBy = "amrita", uploadedByName = "Amrita", caption = "Lotus pond", isCover = true,
        position = 0, url = "/pc/api/activities/7/photos/3", thumbUrl = "/pc/api/activities/7/photos/3?thumb=1", createdAt = 1)

    @Test
    fun decodesAnActivityWithItsPhotosFromTheApi() {
        val body = """{"activities":[{"id":7,"title":"Cubbon Park","status":"done","kind":"out","kind_label":"Out",
            "effort":"planning","duration":"half_day","setting":"outdoor","budget":"low","venue":null,"area":"Ambedkar Veedhi",
            "maps_url":null,"link_url":null,"notes":null,"done_at":"2026-12-20","rating_ayush":5,"rating_amrita":4,
            "rating_avg":4.5,"do_again":true,"pinned":false,"board_x":null,"board_y":null,"added_by":"amrita",
            "added_by_name":"Amrita","created_at":1,"updated_at":2,"photos":[{"id":3,"activity_id":7,"uploaded_by":"amrita",
            "uploaded_by_name":"Amrita","caption":null,"is_cover":true,"position":0,"width":10,"height":10,"url":"/u",
            "thumb_url":"/t","taken_at":null,"created_at":1}],"photo_count":1,"comments":[],"cover_photo_id":3,
            "cover_url":"/u","cover_thumb_url":"/t"}],"meta":{"counts":{"all":1}}}"""
        val card = json.decodeFromString<ActivitiesResponse>(body).activities.single()
        assertEquals(Lattice.Snapshot, card.lattice)
        assertEquals("/t", card.cover?.thumbUrl)
        assertEquals("Half day · Outdoor · ₹", card.facts)
        assertEquals("Ambedkar Veedhi", card.whereabouts)
        assertTrue(card.mapsLink().orEmpty().endsWith(encode("Cubbon Park, Ambedkar Veedhi")))
        assertEquals(true, card.doAgain)
    }

    @Test
    fun aPostcardIsStampedWhenDoneAndShowsAPhotoWhenThereIsOne() {
        val card = idea(1)
        assertEquals(Lattice.Postcard, card.lattice)
        assertEquals(Lattice.Postmarked, card.copy(status = AdventureStatus.Done).lattice)
        assertEquals(Lattice.Snapshot, card.copy(status = AdventureStatus.Done, photos = listOf(photo)).lattice)
        val cards = (1L..60L).map {
            if (it % 3 == 0L) idea(it) else idea(it).copy(status = AdventureStatus.Done,
                photos = if (it % 3 == 1L) listOf(photo) else emptyList())
        }
        val rects = boardLayout(cards).values.toList()
        rects.forEachIndexed { i, a -> for (b in rects.drop(i + 1)) assertFalse(a.overlaps(b)) }
    }

    @Test
    fun onlySearchesMapsWhenThereIsSomewhereToGo() {
        assertNull(idea(1).mapsLink())
        assertNull(idea(1, AdventureKind.Home).copy(area = "HSR").mapsLink())
        assertEquals("https://maps.app.goo.gl/x", idea(1).copy(mapsUrl = "https://maps.app.goo.gl/x").mapsLink())
    }

    @Test
    fun filtersIgnoreTheStatusTabAndSearchCommentsAndCaptions() {
        val card = idea(1).copy(setting = Setting.Outdoor, photos = listOf(photo),
            comments = listOf(Comment(1, "Take the metro", "amrita", "Amrita", 1)))
        val any = ActivitiesFilters(status = AdventureStatus.Done)
        assertTrue(card.matches(any.copy(kind = "out", effort = "easy", setting = "outdoor", addedBy = "ayush")))
        assertTrue(card.matches(any.copy(query = " METRO ")))
        assertTrue(card.matches(any.copy(query = "lotus")))
        assertFalse(card.matches(any.copy(setting = "indoor")))
        assertTrue(card.copy(setting = Setting.Either).matches(any.copy(setting = "indoor")))
        assertFalse(card.matches(any.copy(duration = "short")))
        assertFalse(card.matches(any.copy(budget = "free")))
        assertFalse(card.matches(any.copy(addedBy = "amrita")))
    }

    @Test
    fun tonightStaysHomeOrShortAndTheWeekendGoesOutWithoutTheBigOnes() {
        val cards = listOf(
            idea(1, AdventureKind.Home, Effort.Big), idea(2, duration = TimeNeeded.Short), idea(3, duration = TimeNeeded.HalfDay),
            idea(4, AdventureKind.Trip, Effort.Big), idea(5, AdventureKind.Class, Effort.Planning, TimeNeeded.Short),
            idea(6, AdventureKind.Home).copy(status = AdventureStatus.Done),
        )
        val all = ActivitiesFilters()
        assertEquals(listOf(1L, 2L), cards.pool(Shuffle.Tonight, all).map { it.id })
        assertEquals(listOf(2L, 3L, 5L), cards.pool(Shuffle.Weekend, all).map { it.id })
        assertEquals(listOf(5L), cards.pool(Shuffle.Weekend, all.copy(kind = "class")).map { it.id })
        repeat(20) { assertEquals(1L, cards.deal(Shuffle.Tonight, all, last = 2, random = Random(it))?.id) }
        assertEquals(2L, cards.take(2).drop(1).deal(Shuffle.Tonight, all, last = 2)?.id)
        assertNull(emptyList<Adventure>().deal(Shuffle.Tonight, all, null))
    }

    @Test
    fun editsOnlySendWhatChangedAndCanClearOptionalFacets() {
        val old = idea(1, duration = TimeNeeded.Short).copy(notes = "Bring water", budget = Budget.Low)
        val editor = ActivityEditor.of(old)
        assertEquals(ActivityRequest(), editor.request())
        val edited = editor.copy(fields = editor.fields.copy(title = " Kayaking ", duration = null, budget = "mid", notes = ""))
        assertEquals("""{"title":"Kayaking","duration":"","budget":"mid","notes":""}""", json.encodeToString(edited.request()))
        // A date only belongs to something we did.
        assertNull(editor.copy(fields = editor.fields.copy(doneAt = "2026-12-01")).request().doneAt)
        val done = editor.copy(fields = editor.fields.copy(status = AdventureStatus.Done, doneAt = "2026-12-01")).request()
        assertEquals("""{"status":"done","done_at":"2026-12-01"}""", json.encodeToString(done))
    }

    @Test
    fun takingBackDoAgainSendsAnExplicitNull() {
        assertEquals("""{"do_again":null}""", json.encodeToString(doAgainBody(null)))
        assertEquals("""{"do_again":false}""", json.encodeToString(doAgainBody(false)))
    }

    @Test
    fun aPastedLinkFillsInTheRestWithoutUndoingChoices() {
        val typed = ActivityEditor().typed("Pottery")
        assertEquals("Pottery", typed.fields.title)
        assertFalse(typed.resolving)
        val chosen = typed.copy(fields = typed.fields.copy(effort = "planning", notes = "Ask Riya"))
        assertEquals("planning", chosen.typed("Pottery class").fields.effort)

        val pasted = chosen.typed("https://www.instagram.com/reel/abc/")
        assertTrue(pasted.resolving)
        assertNull(pasted.fields.title)
        val done = pasted.resolved(ResolveActivityResponse(ActivityRequest(title = "Clay Station", kind = "class", setting = "indoor",
            area = "Indiranagar", linkUrl = "https://www.instagram.com/reel/abc/", notes = "From the caption")))
        assertEquals("Clay Station", done.fields.title)
        assertEquals("class", done.fields.kind)
        assertEquals("planning", done.fields.effort)
        assertEquals("Ask Riya", done.fields.notes)
        // Typing over a link starts again from its choices, not from its details.
        val again = done.typed("Kite flying")
        assertEquals("out", again.fields.kind)
        assertEquals("planning", again.fields.effort)
        assertNull(again.fields.area)
    }

    @Test
    fun partnersRatingsAverageOnlyOnceBothAreIn() {
        val mine = idea(1).withRating(amrita = false, hearts = 5)
        assertNull(mine.ratingAvg)
        assertEquals(4.5, mine.withRating(amrita = true, hearts = 4).ratingAvg)
        assertNull(mine.withRating(amrita = true, hearts = 4).withRating(amrita = false, hearts = null).ratingAvg)
    }
}
