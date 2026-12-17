package com.neekhar.watch.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchDeepLinkParserTest {

    @Test
    fun parsesTopLevelTabs() {
        assertEquals(WatchDeepLinkTarget.Route(WatchRoute.Watch), WatchDeepLinkParser.parseUri("neekharwatch://watch"))
        assertEquals(WatchDeepLinkTarget.Route(WatchRoute.Watch), WatchDeepLinkParser.parseUri("neekharwatch://seerr"))
        assertEquals(WatchDeepLinkTarget.Route(WatchRoute.Watch), WatchDeepLinkParser.parseUri("neekharwatch://home"))
        assertEquals(WatchDeepLinkTarget.Route(WatchRoute.Downloads), WatchDeepLinkParser.parseUri("neekharwatch://downloads"))
        assertEquals(WatchDeepLinkTarget.Route(WatchRoute.Downloads), WatchDeepLinkParser.parseUri("neekharwatch://offline"))
        assertEquals(WatchDeepLinkTarget.Route(WatchRoute.Remote), WatchDeepLinkParser.parseUri("neekharwatch://remote"))
        assertEquals(WatchDeepLinkTarget.Route(WatchRoute.Remote), WatchDeepLinkParser.parseUri("neekharwatch://tv-remote"))
        assertEquals(WatchDeepLinkTarget.Route(WatchRoute.Account), WatchDeepLinkParser.parseUri("neekharwatch://account"))
        assertEquals(WatchDeepLinkTarget.Route(WatchRoute.Account), WatchDeepLinkParser.parseUri("neekharwatch://settings"))
        assertEquals(WatchDeepLinkTarget.Route(WatchRoute.ConnectionSettings), WatchDeepLinkParser.parseUri("neekharwatch://connection"))
    }

    @Test
    fun parsesMediaDetailAndPersonRoutes() {
        assertEquals(
            WatchDeepLinkTarget.Route(WatchRoute.SeerrDetail(mediaType = "movie", id = 550)),
            WatchDeepLinkParser.parseUri("neekharwatch://watch/movie/550"),
        )
        assertEquals(
            WatchDeepLinkTarget.Route(WatchRoute.SeerrDetail(mediaType = "tv", id = 1399)),
            WatchDeepLinkParser.parseUri("neekharwatch://seerr/tv/1399"),
        )
        assertEquals(
            WatchDeepLinkTarget.Route(WatchRoute.SeerrDetail(mediaType = "collection", id = 10)),
            WatchDeepLinkParser.parseUri("neekharwatch://media/collection/10"),
        )
        assertEquals(
            WatchDeepLinkTarget.Route(WatchRoute.SeerrPerson(id = 287)),
            WatchDeepLinkParser.parseUri("neekharwatch://watch/person/287"),
        )
        assertEquals(
            WatchDeepLinkTarget.Route(WatchRoute.SeerrPerson(id = 287)),
            WatchDeepLinkParser.parseUri("neekharwatch://person/287"),
        )
    }

    @Test
    fun parsesPlayerAndSyncPlayDeepLinks() {
        assertEquals(
            WatchDeepLinkTarget.Route(
                WatchRoute.WatchPlayer(
                    jellyfinItemId = "jf-123",
                    tmdbId = 550,
                    mediaType = "episode",
                    season = 2,
                    episode = 4,
                    preferOffline = true,
                    syncPlayGroupId = "grp-9",
                    mediaSourceId = "src-1",
                ),
            ),
            WatchDeepLinkParser.parseUri(
                "neekharwatch://play/jf-123?tmdbId=550&mediaType=episode&season=2&episode=4&offline=1&groupId=grp-9&mediaSourceId=src-1",
            ),
        )
        assertEquals(
            WatchDeepLinkTarget.Route(
                WatchRoute.WatchPlayer(
                    jellyfinItemId = "abc",
                    mediaType = "movie",
                    syncPlayGroupId = "room-42",
                ),
            ),
            WatchDeepLinkParser.parseUri("neekharwatch://syncplay/room-42?itemId=abc&mediaType=movie"),
        )
    }

    @Test
    fun parsesInviteLinksAndNormalizesWatchScheme() {
        val target = WatchDeepLinkParser.parseUri("neekharwatch://invite?bundle=abc123")
        assertTrue(target is WatchDeepLinkTarget.Invite)
        assertEquals("pccontrol://invite?bundle=abc123", (target as WatchDeepLinkTarget.Invite).rawInput)

        val httpInvite = WatchDeepLinkParser.parseUri("https://api.neekhar.dev/invite/CODE123456")
        assertEquals(
            WatchDeepLinkTarget.Invite("https://api.neekhar.dev/invite/CODE123456"),
            httpInvite,
        )
    }

    @Test
    fun rejectsUnknownSchemesAndRoutes() {
        assertNull(WatchDeepLinkParser.parseUri(null))
        assertNull(WatchDeepLinkParser.parseUri(""))
        assertNull(WatchDeepLinkParser.parseUri("pccontrol://home"))
        assertNull(WatchDeepLinkParser.parseUri("neekharwatch://unknown-tab"))
        assertNull(WatchDeepLinkParser.parseUri("https://example.com/movies/550"))
    }

    @Test
    fun exposesExactlyFourFocusedBottomTabs() {
        assertEquals(
            listOf(WatchBottomTab.Watch, WatchBottomTab.Downloads, WatchBottomTab.Remote, WatchBottomTab.Account),
            WatchBottomTab.ALL,
        )
    }
}
