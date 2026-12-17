package com.neekhar.watch.platform

import org.junit.Assert.assertEquals
import org.junit.Test

class WatchPushRoutingTest {

    @Test
    fun mapsCategoriesAndKindsToExpectedWatchChannels() {
        assertEquals(WatchNotificationRouter.CH_AVAILABLE, WatchNotificationRouter.resolveChannelId("notify", "available"))
        assertEquals(WatchNotificationRouter.CH_GRABBED, WatchNotificationRouter.resolveChannelId("notify", "grabbed"))
        assertEquals(WatchNotificationRouter.CH_PROBLEMS, WatchNotificationRouter.resolveChannelId("notify", "problems"))
        assertEquals(WatchNotificationRouter.CH_SYNCPLAY, WatchNotificationRouter.resolveChannelId("syncplay", null))
        assertEquals(WatchNotificationRouter.CH_DOWNLOADS, WatchNotificationRouter.resolveChannelId("downloads", null))
        assertEquals(WatchNotificationRouter.CH_MEDIA, WatchNotificationRouter.resolveChannelId("media", "jellyfin"))
        assertEquals(WatchNotificationRouter.CH_MESSAGES, WatchNotificationRouter.resolveChannelId("notify", "other"))
    }

    @Test
    fun rewritesPcControlWatchLinksToNeekharWatchScheme() {
        assertEquals(
            "neekharwatch://watch/movie/550",
            WatchNotificationRouter.resolveTapUri(
                kind = "notify",
                category = "available",
                link = "pccontrol://seerr/movie/550",
            ),
        )
        assertEquals(
            "neekharwatch://remote",
            WatchNotificationRouter.resolveTapUri(
                kind = "tv_remote",
                category = null,
                link = "pccontrol://tv-remote",
            ),
        )
        assertEquals(
            "neekharwatch://downloads",
            WatchNotificationRouter.resolveTapUri(
                kind = "downloads",
                category = "downloads",
                link = "pccontrol://downloads",
            ),
        )
    }

    @Test
    fun routesSyncPlayAndMediaMetadataWithoutExplicitLink() {
        assertEquals(
            "neekharwatch://syncplay/group-7?itemId=item-9",
            WatchNotificationRouter.resolveTapUri(
                kind = "syncplay",
                category = "syncplay",
                groupId = "group-7",
                itemId = "item-9",
            ),
        )
        assertEquals(
            "neekharwatch://watch/tv/1399",
            WatchNotificationRouter.resolveTapUri(
                kind = "notify",
                category = "available",
                tmdbId = 1399,
                mediaType = "tv",
            ),
        )
        assertEquals(
            "neekharwatch://watch",
            WatchNotificationRouter.resolveTapUri(
                kind = "notify",
                category = "available",
                link = "https://evil.example.com/phish",
                allowedHosts = setOf("api.neekhar.dev"),
            ),
        )
    }
}
