package com.neekhar.pccontrol.feature.home

import com.neekhar.pccontrol.core.network.PcApiClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScrapbookSummaryTest {
    private val json = PcApiClient.DefaultJson

    @Test
    fun decodesTheSummaryAndCaptionsTheLatestMemory() {
        val summary = json.decodeFromString<ScrapbookSummary>("""{"places":{"wanted":3,"done":17},"movies":{"wanted":9,"done":2},
            "activities":{"wanted":1,"done":3},"latest":{"board":"places","id":24,"title":"Nagarjuna","subtitle":"Visited · Residency Road",
            "thumb_url":"/pc/api/places/24/photos/1?thumb=1","by":"amrita","by_name":"Amrita","at":1798545600,"date":"2026-12-29",
            "comment":{"body":"That podi!","by_name":"Amrita"}}}""")
        assertEquals(3, summary.places.wanted)
        assertEquals("Visited · Residency Road · 29 Dec", summary.latest?.caption())
        assertEquals("That podi!", summary.latest?.comment?.body)
    }

    @Test
    fun anEmptyScrapbookHasNoMemory() {
        val summary = json.decodeFromString<ScrapbookSummary>("""{"places":{"wanted":0,"done":0},"latest":null}""")
        assertNull(summary.latest)
        assertEquals(0, summary.activities.wanted)
        assertEquals("Did it", ScrapbookLatest("activities", 1, "Walk", "Did it").caption())
    }
}
