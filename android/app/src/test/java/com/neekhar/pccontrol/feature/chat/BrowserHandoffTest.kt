package com.neekhar.pccontrol.feature.chat

import com.neekhar.pccontrol.core.platform.ChatForegroundState
import com.neekhar.pccontrol.navigation.DeepLinkParser
import com.neekhar.pccontrol.navigation.DeepLinkTarget
import com.neekhar.pccontrol.navigation.PcRoute
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserHandoffTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun createdCardSurvivesOlderMessagesAndReplayCannotReopenCompletedCard() {
        val session = """{"id":"ho_test","status":"active","captcha_rect":null,"created_at":1797957102179,"expires_at":1797957402179}"""
        val created = ChatLogic.parseChatSseBlocks(
            "id: 210\nevent: browser_handoff\ndata: " +
                """{"event":"created","session":$session,"sessions":[$session],"ts":1797957102}""" + "\n\n",
            json,
        ).events.single() as ChatSseEvent.BrowserHandoff
        val live = ChatReducer.onSseEvent(ChatUiState(), created)
        assertEquals("ho_test", live.visibleBrowserHandoff?.id)
        assertEquals(210L, live.handoffEventId)
        val opened = live.copy(activeBrowserHandoffId = "ho_test")
        val late = ChatMessagesResponse(lastEventId = 209L, browserHandoffs = emptyList())
        assertEquals("ho_test", ChatReducer.onMessagesLoaded(opened, late).activeBrowserHandoff?.id)

        val snapshot = ChatLogic.parseChatSseBlocks(
            "id: 223\nevent: snapshot\ndata: " +
                """{"last_event_id":223,"browser_handoffs":[]}""" + "\n\n",
            json,
        ).events.single()
        val completed = ChatReducer.onSseEvent(opened, snapshot)
        assertNull(completed.activeBrowserHandoffId)
        assertNull(ChatReducer.onSseEvent(completed, created).visibleBrowserHandoff)
        val restarted = ChatReducer.onSseEvent(completed, (snapshot as ChatSseEvent.Snapshot).copy(lastEventId = 0L))
        assertEquals("ho_test", ChatReducer.onSseEvent(restarted, created.copy(eventId = 1L)).visibleBrowserHandoff?.id)
    }

    @Test
    fun foregroundOnlySuppressesPushForTheDisplayedHandoff() {
        try {
            ChatForegroundState.visible = true
            assertFalse(ChatForegroundState.isShowingHandoff("ho_test"))
            ChatForegroundState.visibleHandoffId = "ho_test"
            assertFalse(ChatForegroundState.isShowingHandoff("ho_other"))
            assertTrue(ChatForegroundState.isShowingHandoff("ho_test"))
            ChatForegroundState.visible = false
            assertFalse(ChatForegroundState.isShowingHandoff("ho_test"))
        } finally {
            ChatForegroundState.visibleHandoffId = null
            ChatForegroundState.visible = false
        }
    }

    @Test
    fun screenToViewportMapsLetterboxedAndZoomedCoordinatesAccurately() {
        // 1000x2000 portrait phone canvas showing 1000x1000 viewport -> fitScale=1f, originY=500f
        val (x1, y1) = BrowserHandoffGeometry.screenToViewport(
            touchX = 500f,
            touchY = 1000f,
            canvasWidthPx = 1000f,
            canvasHeightPx = 2000f,
            viewportWidth = 1000,
            viewportHeight = 1000,
            scale = 1f,
            offsetX = 0f,
            offsetY = 0f,
        )
        assertEquals(500, x1)
        assertEquals(500, y1)

        // Zoomed 2x and panned by (-500, 0): canvas x=600 maps back to unscaled x=800 -> viewport x=800
        val (x2, y2) = BrowserHandoffGeometry.screenToViewport(
            touchX = 600f,
            touchY = 1000f,
            canvasWidthPx = 1000f,
            canvasHeightPx = 2000f,
            viewportWidth = 1000,
            viewportHeight = 1000,
            scale = 2f,
            offsetX = -500f,
            offsetY = 0f,
        )
        assertEquals(800, x2)
        assertEquals(500, y2)
    }

    @Test
    fun computeCaptchaZoomTargetZoomsAndCentersOnCaptchaRect() {
        val rect = ViewportRect(x = 400f, y = 320f, width = 304f, height = 78f)
        val (scale, offX, offY) = BrowserHandoffGeometry.computeCaptchaZoomTarget(
            rect = rect,
            canvasWidthPx = 1080f,
            canvasHeightPx = 2000f,
            viewportWidth = 1280,
            viewportHeight = 800,
        )
        assertTrue("Expected scale >= 1.5f, got $scale", scale >= 1.5f)
        assertTrue("Expected scale <= 5f, got $scale", scale <= BrowserHandoffGeometry.MAX_ZOOM)

        // Tapping center of screen after zoom should land near center of captcha_rect
        val (vx, vy) = BrowserHandoffGeometry.screenToViewport(
            touchX = 540f,
            touchY = 1000f,
            canvasWidthPx = 1080f,
            canvasHeightPx = 2000f,
            viewportWidth = 1280,
            viewportHeight = 800,
            scale = scale,
            offsetX = offX,
            offsetY = offY,
        )
        val expectedCx = (rect.x + rect.width / 2f).toInt()
        val expectedCy = (rect.y + rect.height / 2f).toInt()
        assertTrue("vx=$vx should be near $expectedCx", kotlin.math.abs(vx - expectedCx) <= 20)
        assertTrue("vy=$vy should be near $expectedCy", kotlin.math.abs(vy - expectedCy) <= 80)
    }

    @Test
    fun chatSseParsesSnapshotAndBrowserHandoffEventsAndUpdatesReducer() {
        val sse = buildString {
            append("event: snapshot\n")
            append(
                """data: {"engine":"claude","running":true,"queued_ids":[],"browser_handoffs":[{"id":"ho_test01","domain":"hsbc.mandatehq.com","reason":"Solve reCAPTCHA","status":"active","viewport":{"width":1280,"height":800},"captcha_rect":{"x":400,"y":320,"width":304,"height":78},"created_at":1700000000000,"expires_at":1700000300000}],"ts":1700000001}"""
            )
            append("\n\n")
            append("event: browser_handoff\n")
            append(
                """data: {"type":"browser_handoff","event":"completed","session":{"id":"ho_test01","domain":"hsbc.mandatehq.com","status":"done"},"sessions":[],"ts":1700000020}"""
            )
            append("\n\n")
        }

        val parsed = ChatLogic.parseChatSseBlocks(sse, json)
        assertEquals(2, parsed.events.size)

        val snap = parsed.events[0] as ChatSseEvent.Snapshot
        assertEquals(1, snap.browserHandoffs?.size)
        assertEquals("ho_test01", snap.browserHandoffs?.first()?.id)

        val afterSnap = ChatReducer.onSseEvent(ChatUiState(), snap)
        assertNotNull(afterSnap.visibleBrowserHandoff)
        assertEquals("hsbc.mandatehq.com", afterSnap.visibleBrowserHandoff?.displayDomain)

        val opened = afterSnap.copy(activeBrowserHandoffId = "ho_test01")
        assertNotNull(opened.activeBrowserHandoff)

        val doneEv = parsed.events[1] as ChatSseEvent.BrowserHandoff
        val afterDone = ChatReducer.onSseEvent(opened, doneEv)
        assertTrue(afterDone.browserHandoffs.isEmpty())
        assertNull(afterDone.activeBrowserHandoffId)
        assertNull(afterDone.visibleBrowserHandoff)
    }

    @Test
    fun deepLinkParserRecognizesBrowserHandoffLinks() {
        assertEquals(
            DeepLinkTarget.BrowserHandoff("ho_abc123"),
            DeepLinkParser.parseUri("pccontrol://chat?handoff=ho_abc123"),
        )
        assertEquals(
            DeepLinkTarget.BrowserHandoff("ho_abc123"),
            DeepLinkParser.parseUri("pccontrol://browser-handoff/ho_abc123"),
        )
        assertEquals(
            DeepLinkTarget.Route(PcRoute.Chat),
            DeepLinkParser.parseUri("pccontrol://chat"),
        )
    }
}
