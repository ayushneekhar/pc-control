package com.neekhar.pccontrol.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepLinkParserTest {

    @Test
    fun parsesPcControlSchemeRoutesAndLegacyAliases() {
        assertEquals(DeepLinkTarget.Route(PcRoute.Home), DeepLinkParser.parseUri("pccontrol://routes"))
        assertEquals(DeepLinkTarget.Route(PcRoute.Home), DeepLinkParser.parseUri("pccontrol://home"))
        assertEquals(
            DeepLinkTarget.Route(PcRoute.System(initialTab = "vitals")),
            DeepLinkParser.parseUri("pccontrol://vitals"),
        )
        assertEquals(
            DeepLinkTarget.Route(PcRoute.System(initialTab = "services")),
            DeepLinkParser.parseUri("pccontrol://health"),
        )
        assertEquals(
            DeepLinkTarget.Route(PcRoute.System(initialTab = "services")),
            DeepLinkParser.parseUri("pccontrol://services"),
        )
        assertEquals(
            DeepLinkTarget.Route(PcRoute.ServiceDetail(unit = "catdetect.service")),
            DeepLinkParser.parseUri("pccontrol://service/catdetect.service"),
        )
        assertEquals(
            DeepLinkTarget.Route(PcRoute.Root(requestId = "req-42")),
            DeepLinkParser.parseUri("pccontrol://root/req-42"),
        )
        assertEquals(
            DeepLinkTarget.WatchAppHandoff("pccontrol://seerr/movie/550"),
            DeepLinkParser.parseUri("pccontrol://seerr/movie/550"),
        )
        assertEquals(
            DeepLinkTarget.WatchAppHandoff("pccontrol://watch"),
            DeepLinkParser.parseUri("pccontrol://watch"),
        )
        assertEquals(
            DeepLinkTarget.WatchAppHandoff("pccontrol://watch/tv/95480"),
            DeepLinkParser.parseUri("pccontrol://watch/tv/95480"),
        )
        assertEquals(
            DeepLinkTarget.WatchAppHandoff("pccontrol://seerr/person/287"),
            DeepLinkParser.parseUri("pccontrol://seerr/person/287"),
        )
        assertEquals(
            DeepLinkTarget.Route(PcRoute.UsageAccountDetail(accountId = "claude-main")),
            DeepLinkParser.parseUri("pccontrol://agent-usage/claude-main"),
        )
        assertEquals(
            DeepLinkTarget.Route(PcRoute.Cams(initialTab = "replay")),
            DeepLinkParser.parseUri("pccontrol://cams?tab=replay"),
        )
        assertEquals(DeepLinkTarget.Route(PcRoute.Chat), DeepLinkParser.parseUri("pccontrol://chat"))
        assertEquals(DeepLinkTarget.Route(PcRoute.Space), DeepLinkParser.parseUri("pccontrol://space"))
        assertEquals(DeepLinkTarget.Route(PcRoute.Downloads), DeepLinkParser.parseUri("pccontrol://downloads"))
        assertEquals(DeepLinkTarget.Route(PcRoute.Expenses), DeepLinkParser.parseUri("pccontrol://expenses"))
        assertEquals(DeepLinkTarget.Route(PcRoute.Places()), DeepLinkParser.parseUri("pccontrol://places"))
        assertEquals(DeepLinkTarget.Route(PcRoute.Places("activities")), DeepLinkParser.parseUri("pccontrol://places/Activities"))
        assertEquals(DeepLinkTarget.Route(PcRoute.Places("movies", 7)), DeepLinkParser.parseUri("pccontrol://places/movies/7"))
        assertEquals(DeepLinkTarget.Route(PcRoute.Places("movies")), DeepLinkParser.parseUri("pccontrol://places/movies/0"))
        assertEquals(DeepLinkTarget.Route(PcRoute.Jobs()), DeepLinkParser.parseUri("pccontrol://jobs"))
        assertEquals(DeepLinkTarget.Route(PcRoute.AgentSettings), DeepLinkParser.parseUri("pccontrol://agent-settings"))
        assertEquals(DeepLinkTarget.Route(PcRoute.AgentView), DeepLinkParser.parseUri("pccontrol://agent-view"))
        assertEquals(
            DeepLinkTarget.Route(PcRoute.AgentRule(ruleId = "r-1")),
            DeepLinkParser.parseUri("pccontrol://agent-rule/r-1"),
        )
        assertEquals(
            DeepLinkTarget.WatchAppHandoff("pccontrol://tv-remote"),
            DeepLinkParser.parseUri("pccontrol://tv-remote"),
        )
        assertEquals(
            DeepLinkTarget.WatchAppHandoff("pccontrol://tv"),
            DeepLinkParser.parseUri("pccontrol://tv"),
        )
    }

    @Test
    fun parsesJobsProfileDeepLinks() {
        assertEquals(
            DeepLinkTarget.Route(PcRoute.Jobs(initialProfile = null)),
            DeepLinkParser.parseUri("pccontrol://jobs"),
        )
        assertEquals(
            DeepLinkTarget.Route(PcRoute.Jobs(initialProfile = "amrita")),
            DeepLinkParser.parseUri("pccontrol://jobs?profile=amrita"),
        )
        assertEquals(
            DeepLinkTarget.Route(PcRoute.Jobs(initialProfile = "amrita")),
            DeepLinkParser.parseUri("pccontrol://jobs/amrita"),
        )
        assertEquals(
            DeepLinkTarget.Route(PcRoute.Jobs(initialProfile = "ayush")),
            DeepLinkParser.parseUri("pccontrol://jobs/ayush"),
        )
        assertEquals(
            DeepLinkTarget.Route(PcRoute.Jobs(initialProfile = "ayush")),
            DeepLinkParser.parseUri("pccontrol://jobs?profile=ayush"),
        )
        assertEquals(
            DeepLinkTarget.Route(PcRoute.Jobs(initialProfile = "amrita")),
            DeepLinkParser.parseUri("pccontrol://jobs/Amrita"),
        )
        // Path segment wins over the query string.
        assertEquals(
            DeepLinkTarget.Route(PcRoute.Jobs(initialProfile = "amrita")),
            DeepLinkParser.parseUri("pccontrol://jobs/amrita?profile=ayush"),
        )
        // Unknown ids are dropped instead of reaching the API.
        assertEquals(
            DeepLinkTarget.Route(PcRoute.Jobs(initialProfile = null)),
            DeepLinkParser.parseUri("pccontrol://jobs?profile=bob"),
        )
        assertEquals(
            DeepLinkTarget.Route(PcRoute.Jobs(initialProfile = null)),
            DeepLinkParser.parseUri("pccontrol://jobs/unknown"),
        )
        assertEquals(
            DeepLinkTarget.Route(PcRoute.Jobs(initialProfile = null)),
            DeepLinkParser.parseUri("pccontrol://jobs?profile="),
        )
    }

    @Test
    fun parsesT3ThreadAppLink() {
        val url = "https://app.t3.codes/threads/env_123/thread_abc"
        val parsed = DeepLinkParser.parseUri(url)
        assertEquals(
            DeepLinkTarget.T3Thread(
                environmentId = "env_123",
                threadId = "thread_abc",
                originalUrl = url,
            ),
            parsed,
        )
    }

    @Test
    fun ignoresUnknownSchemesAndHosts() {
        assertNull(DeepLinkParser.parseUri("https://example.com/threads/a/b"))
        assertNull(DeepLinkParser.parseUri(""))
        assertNull(DeepLinkParser.parseUri(null))
    }

    @Test
    fun parsesSharedYoutubeMagnetAndMediaUrls() {
        val yt = DeepLinkParser.parseSharedText("Check out this track https://youtu.be/dQw4w9WgXcQ?si=abc")
        assertTrue(yt is SharedContent.Youtube)
        assertEquals("https://youtu.be/dQw4w9WgXcQ?si=abc", (yt as SharedContent.Youtube).url)

        val mag = DeepLinkParser.parseSharedText("magnet:?xt=urn:btih:ABCDEF1234567890&dn=Ubuntu+ISO")
        assertTrue(mag is SharedContent.Magnet)
        assertEquals("Ubuntu ISO", (mag as SharedContent.Magnet).name)

        val imdb = DeepLinkParser.parseSharedText("https://www.imdb.com/title/tt0137523/")
        assertEquals(
            SharedContent.MediaUrl(
                url = "https://www.imdb.com/title/tt0137523/",
                source = SharedContent.MediaSource.Imdb,
            ),
            imdb,
        )

        val tmdb = DeepLinkParser.parseSharedText("https://www.themoviedb.org/tv/1396")
        assertEquals(
            SharedContent.MediaUrl(
                url = "https://www.themoviedb.org/tv/1396",
                source = SharedContent.MediaSource.Tmdb,
            ),
            tmdb,
        )

        val boxd = DeepLinkParser.parseSharedText("https://boxd.it/2a9q")
        assertEquals(
            SharedContent.MediaUrl(
                url = "https://boxd.it/2a9q",
                source = SharedContent.MediaSource.Letterboxd,
            ),
            boxd,
        )

        val unsupported = DeepLinkParser.parseSharedText("hello world")
        assertTrue(unsupported is SharedContent.Unsupported)
    }
}
