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

    @Test
    fun uploadedCoverWinsOverScrapedThumbnailAtBothSizes() {
        val photo = """
            {"id":19,"place_id":7,"uploaded_by":"amrita","uploaded_by_name":"Amrita","caption":"brunch",
             "item_id":2,"item_name":"Latte","is_cover":true,"position":1,"width":1920,"height":1080,
             "url":"/pc/api/places/7/photos/19","thumb_url":"/pc/api/places/7/photos/19?thumb=1",
             "taken_at":1700000111,"created_at":1700000123}
        """
        val place = json.decodeFromString<Place>(
            sample.dropLast(1) + ""","pinned":true,"best_dish":"Latte","photos":[$photo]}""",
        )
        val cover = place.photos.single()
        assertTrue(place.pinned)
        assertEquals("Latte", place.bestDish)
        assertEquals(2L, cover.itemId)
        assertEquals(1700000111L, cover.takenAt)
        assertEquals("Amrita", cover.uploadedByName)
        val first = cover.copy(id = 18, isCover = false, url = "other", thumbUrl = "other-thumb")
        val board = place.copy(photos = listOf(first, cover))
        assertEquals("/pc/api/places/7/photos/19?thumb=1", board.picture(true))
        assertEquals("/pc/api/places/7/photos/19", board.picture(false))
        assertEquals("other-thumb", place.copy(photos = listOf(first)).picture(true))
        assertEquals(place.thumbnail, place.copy(photos = emptyList()).picture(true))
        assertNull(place.copy(photos = emptyList(), thumbnail = null).picture(false))
    }

    @Test
    fun patchesDoNotClearOtherPhotoFields() {
        assertEquals("""{"pinned":false}""", json.encodeToString(PlaceRequest(pinned = false)))
        assertEquals("""{"is_cover":true}""", json.encodeToString(makeCover))
        assertEquals("""{"item_id":2}""", json.encodeToString(photoTag(2)))
        assertEquals("""{"item_id":null}""", json.encodeToString(photoTag(null)))
        assertEquals("""{"caption":null}""", json.encodeToString(photoCaption("  ")))
        assertEquals("""{"caption":"First visit"}""", json.encodeToString(photoCaption(" First visit ")))
    }

    @Test
    fun orderAgainFiltersByLoggerAndPreservesShuffledKeysAcrossReceiptChanges() {
        val item = json.encodeToString(json.decodeFromString<Place>(sample).items.single())
        val response = json.decodeFromString<OrderAgainResponse>(
            """{"count":1,"items":[{"key":"7:2","item_id":2,"name":"Latte","note":null,
              "loved_by":"ayush","loved_by_name":"Ayush","item":$item,"place_id":7,"place_name":"Nook",
              "area":"HSR","city":"Bengaluru","category":"cafe","category_label":"Cafe",
              "status":"visited","visited_at":"2026-12-28","rating_avg":4.5,"photo_id":19,
              "photo_url":"/pc/api/places/7/photos/19","photo_thumb_url":"/pc/api/places/7/photos/19?thumb=1",
              "photo_source":"dish"}]}""",
        )
        val latte = response.items.single()
        assertEquals("dish", latte.photoSource)
        assertEquals("28 DEC", stampDate(latte.visitedAt))
        assertEquals(latte.photoUrl + "?thumb=1", latte.photoThumbUrl)
        assertTrue(latte.mapsLink().contains("Nook"))
        val cake = latte.copy(key = "7:3", name = "Cake", lovedBy = "amrita")
        val list = listOf(latte, cake)
        val keys = list.shuffleKeys()
        assertEquals(listOf("7:3", "7:2"), keys)
        assertEquals(listOf(cake), list.menu(PlacesFilters(addedBy = "amrita", query = "hSr"), keys))
        assertEquals(listOf(latte), list.menu(PlacesFilters(query = "lat"), keys))
        val mint = latte.copy(key = "7:4", name = "Mint")
        assertEquals(listOf(cake, mint), listOf(mint, cake).menu(PlacesFilters(), keys))
    }

    @Test
    fun boardGroupingMotionAndReceiptCycleMatchTheScrapbook() {
        val areas = listOf("", "Bellandur", "HSR", " hsr ")
        val groups = areas.sections(true) { it }
        assertEquals(listOf("HSR", "Bellandur", "Somewhere else"), groups.map { it.first })
        assertEquals(areas.takeLast(2), groups.first().second)
        assertEquals(areas, areas.sections(false) { it }.single().second)
        assertEquals(tilt(7, false), tilt(7, false))
        assertTrue(tilt(7, false) in -2f..2f)
        assertEquals(0f, tilt(7, true))
        assertEquals(Verdict.Loved, nextVerdict(null))
        assertEquals(Verdict.Good, nextVerdict(Verdict.Loved))
        assertEquals(Verdict.Meh, nextVerdict(Verdict.Good))
        assertEquals(Verdict.Skip, nextVerdict(Verdict.Meh))
        assertNull(nextVerdict(Verdict.Skip))
    }

    @Test
    fun photoSizingPreservesAspectRatioAndNeverUpscales() {
        assertEquals(1920 to 1440, photoDimensions(4096, 3072))
        assertEquals(960 to 1920, photoDimensions(2200, 4400))
        assertEquals(400 to 300, photoDimensions(400, 300))
        assertEquals(1 to 1920, photoDimensions(1, 8000))
    }
}
