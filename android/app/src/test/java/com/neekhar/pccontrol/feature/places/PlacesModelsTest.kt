package com.neekhar.pccontrol.feature.places

import com.neekhar.pccontrol.core.network.PcApiClient
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlacesModelsTest {
    private val json = PcApiClient.DefaultJson
    private val sample = """
        {
          "id": 7, "name": "Nook", "status": "visited", "area": null, "category": "cafe",
          "category_label": "Cafe", "city": "Bengaluru", "rating_ayush": 4, "rating_amrita": null,
          "added_by": "amrita", "added_by_name": "Amrita", "visited_at": "2026-12-12",
          "thumbnail": "/pc/api/places/7/thumbnail?v=abc", "notes": "Upstairs",
          "created_at": 1700000000, "updated_at": 1700000123,
          "items": [{"id": 2, "name": "Latte", "verdict": "loved", "note": null, "added_by": "ayush",
            "added_by_name": "Ayush", "position": 0, "created_at": 1700000123, "updated_at": 1700000123}]
        }
    """.trimIndent()

    @Test
    fun listAndFacetsDecode() {
        val response = json.decodeFromString<PlacesResponse>(
            """{"places":[$sample],"meta":{"areas":[],"cities":["Bengaluru"],
                "categories":[{"id":"cafe","label":"Cafe","count":1}],
                "people":[{"id":"amrita","name":"Amrita"}],
                "counts":{"all":1,"visited":1,"want_to_go":0,"ayush":0,"amrita":1,"total":1}}}""",
        )
        val place = response.places.single()
        assertEquals(PlaceStatus.Visited, place.status)
        assertEquals("Amrita", place.addedByName)
        assertEquals(Verdict.Loved, place.items.single().verdict)
        assertEquals(0, response.meta.counts.wantToGo)
        assertEquals("/pc/api/places/7/thumbnail?v=abc", place.thumbnail)
        assertTrue(place.mapsLink().contains("Nook%2C+Bengaluru"))
    }

    @Test
    fun optimisticRatingOnlyUpdatesTheCurrentUserAndRollsBackBothSurfaces() {
        val place = json.decodeFromString<Place>(sample)
        val state = PlacesState(places = listOf(place), selected = place)
        val rated = state.replace(place.withRating(amrita = true, stars = 5))
        assertEquals(4, rated.selected?.ratingAyush)
        assertEquals(5, rated.places.single().ratingAmrita)
        assertEquals(4.5, rated.selected?.ratingAvg)
        assertNull(rated.places.single().withRating(false, null).ratingAvg)
        assertEquals(state, rated.replace(place))
    }

    @Test
    fun editsAreSparseAndClearsAreExplicit() {
        val place = json.decodeFromString<Place>(sample)
        val editor = PlaceEditor(original = place, fields = PlaceRequest(name = place.name, notes = ""))
        assertEquals("""{"notes":""}""", json.encodeToString(editor.request()))
        assertEquals("""{"status":"want_to_go"}""", json.encodeToString(PlaceRequest(status = PlaceStatus.Wanted)))
        assertEquals("""{"rating":null}""", ratingJson.encodeToString(RateRequest(null)))
        assertEquals("""{"rating":3}""", ratingJson.encodeToString(RateRequest(3)))
        assertEquals("""{"verdict":null}""", json.encodeToString(clearVerdictBody))
        assertEquals("""{"verdict":"skip"}""", json.encodeToString(PlaceItemRequest(verdict = Verdict.Skip)))
    }

    @Test
    fun blockedFetchStillPrefillsCleanLinkAndKeepsStatus() {
        val response = json.decodeFromString<ResolveUrlResponse>(
            """{"ok":true,"source":"instagram","url":"https://instagram.com/reel/a/",
                "resolved_url":"https://www.instagram.com/reel/a/","fetched":false,
                "suggestion":{"instagram_url":"https://www.instagram.com/reel/a/","area":"HSR"},
                "preview":{},"warnings":["No preview"]}""",
        )
        val editor = PlaceEditor(fields = PlaceRequest(status = PlaceStatus.Visited)).resolved(response)
        assertEquals(PlaceStatus.Visited, editor.fields.status)
        assertEquals("HSR", editor.fields.area)
        assertEquals(response.resolvedUrl, editor.fields.instagramUrl)
        assertEquals("No preview", editor.hint)
        assertNull(editor.fields.name)
    }

    @Test
    fun searchEncodesEachFacetAndOmitsInactiveFilters() {
        assertEquals(
            "/pc/api/places?added_by=ayush&area=MG+Road&q=tea+%26+cake&sort=recent",
            PlacesFilters(status = null, addedBy = "ayush", area = "MG Road", query = " tea & cake ").path(),
        )
    }
}
