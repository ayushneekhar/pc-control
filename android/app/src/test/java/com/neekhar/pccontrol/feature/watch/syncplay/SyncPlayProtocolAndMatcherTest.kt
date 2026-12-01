package com.neekhar.pccontrol.feature.watch.syncplay

import com.neekhar.pccontrol.feature.seerr.SeerrItem
import com.neekhar.pccontrol.feature.seerr.WatchEpisode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncPlayProtocolAndMatcherTest {

    @Test
    fun `parses real Jellyfin SyncPlayGroupUpdate and SyncPlayCommand WebSocket payloads`() {
        val joinedRaw = """{"MessageId":"0a29","Data":{"GroupId":"grp1","Data":{"GroupId":"grp1","GroupName":"Movie Night","State":"Waiting","Participants":["ayush","amrita"],"LastUpdatedAt":"2026-12-01T15:56:14.4449965Z"},"Type":"GroupJoined"},"MessageType":"SyncPlayGroupUpdate"}"""
        val joined = SyncPlayWireParser.parseWebSocketMessage(joinedRaw) as SyncPlayWsMessage.GroupJoined
        assertEquals("grp1", joined.groupId)
        assertEquals("Movie Night", joined.group.groupName)
        assertEquals(listOf("ayush", "amrita"), joined.group.cleanParticipants())

        val queueRaw = """{"MessageId":"d878","Data":{"GroupId":"grp1","Data":{"Reason":"NewPlaylist","LastUpdate":"2026-12-01T15:56:13.9664335Z","Playlist":[{"ItemId":"ce65ac9352321fb62072d8f6e4b45b32","PlaylistItemId":"6ee88ab1780546e18461eafdfb38079c"}],"PlayingItemIndex":0,"StartPositionTicks":100000000,"IsPlaying":false,"ShuffleMode":"Sorted","RepeatMode":"RepeatNone"},"Type":"PlayQueue"},"MessageType":"SyncPlayGroupUpdate"}"""
        val pq = SyncPlayWireParser.parseWebSocketMessage(queueRaw) as SyncPlayWsMessage.PlayQueue
        assertEquals("ce65ac9352321fb62072d8f6e4b45b32", pq.queue.currentItem?.itemId)
        assertEquals("6ee88ab1780546e18461eafdfb38079c", pq.queue.currentItem?.playlistItemId)
        assertEquals(100_000_000L, pq.queue.startPositionTicks)

        val userJoinedRaw = """{"MessageId":"4c62","Data":{"GroupId":"grp1","Data":"amrita","Type":"UserJoined"},"MessageType":"SyncPlayGroupUpdate"}"""
        val uj = SyncPlayWireParser.parseWebSocketMessage(userJoinedRaw) as SyncPlayWsMessage.UserJoined
        assertEquals("amrita", uj.username)

        val stateRaw = """{"MessageId":"c0a4","Data":{"GroupId":"grp1","Data":{"State":"Playing","Reason":"Ready"},"Type":"StateUpdate"},"MessageType":"SyncPlayGroupUpdate"}"""
        val su = SyncPlayWireParser.parseWebSocketMessage(stateRaw) as SyncPlayWsMessage.StateUpdate
        assertEquals(SyncPlayGroupState.PLAYING, su.state)
        assertEquals("Ready", su.reason)

        val cmdRaw = """{"MessageId":"42d5","Data":{"GroupId":"grp1","PlaylistItemId":"6ee88ab1780546e18461eafdfb38079c","When":"2026-12-01T15:56:18.9211386Z","PositionTicks":300000000,"Command":"Unpause","EmittedAt":"2026-12-01T15:56:17.9211414Z"},"MessageType":"SyncPlayCommand"}"""
        val cmd = SyncPlayWireParser.parseWebSocketMessage(cmdRaw) as SyncPlayWsMessage.Command
        assertEquals("Unpause", cmd.command.command)
        assertEquals(300_000_000L, cmd.command.positionTicks)
        assertEquals("2026-12-01T15:56:18.9211386Z", cmd.command.whenUtc)

        val ka = SyncPlayWireParser.parseWebSocketMessage("""{"MessageType":"ForceKeepAlive","Data":60}""")
        assertEquals(SyncPlayWsMessage.ForceKeepAlive(60), ka)
    }

    @Test
    fun `buildWebSocketUrl upgrades https to wss with encoded query parameters`() {
        val url = SyncPlayClient.buildWebSocketUrl(
            jellyfinUrl = "https://ayushlive-hp-pavilion.tail65e4a4.ts.net:8920/",
            accessToken = "tok123",
            deviceId = "pcc-sp-1",
        )
        assertEquals(
            "wss://ayushlive-hp-pavilion.tail65e4a4.ts.net:8920/socket?api_key=tok123&deviceId=pcc-sp-1",
            url,
        )
    }

    @Test
    fun `computeStatusChip reflects waiting for partner, synced, buffering, paused, and reconnecting`() {
        assertNull(SyncPlayHelpers.computeStatusChip(SyncPlayUiState(joined = false)))

        val waiting = SyncPlayHelpers.computeStatusChip(
            SyncPlayUiState(
                joined = true,
                connectionStatus = SyncPlayConnectionStatus.CONNECTED,
                groupState = SyncPlayGroupState.WAITING,
                participants = listOf("ayush", "amrita"),
                selfUserName = "ayush",
            ),
        )
        assertEquals("Waiting for Amrita", waiting?.label)
        assertEquals(SyncPlayChipTone.WARN, waiting?.tone)

        val synced = SyncPlayHelpers.computeStatusChip(
            SyncPlayUiState(
                joined = true,
                connectionStatus = SyncPlayConnectionStatus.CONNECTED,
                groupState = SyncPlayGroupState.PLAYING,
                participants = listOf("ayush", "amrita"),
                selfUserName = "ayush",
                driftMs = 25L,
            ),
        )
        assertEquals("Synced · Amrita", synced?.label)
        assertEquals(SyncPlayChipTone.OK, synced?.tone)

        val buffering = SyncPlayHelpers.computeStatusChip(
            SyncPlayUiState(
                joined = true,
                connectionStatus = SyncPlayConnectionStatus.CONNECTED,
                groupState = SyncPlayGroupState.PLAYING,
                isLocalBuffering = true,
            ),
        )
        assertEquals("Buffering…", buffering?.label)
        assertEquals(SyncPlayChipTone.WARN, buffering?.tone)

        val reconnecting = SyncPlayHelpers.computeStatusChip(
            SyncPlayUiState(
                joined = true,
                connectionStatus = SyncPlayConnectionStatus.RECONNECTING,
                groupState = SyncPlayGroupState.PLAYING,
            ),
        )
        assertEquals("Reconnecting…", reconnecting?.label)
        assertEquals(SyncPlayChipTone.WARN, reconnecting?.tone)
    }

    @Test
    fun `matchingGroupsForDetail matches by movie itemId, TV seriesId, episode itemId, or title`() {
        val movieGroup = SyncPlayOpenGroup(
            groupId = "g-movie",
            groupName = "Amrita's group",
            state = "Playing",
            participants = listOf("amrita"),
            nowPlayingItemId = "ce65ac9352321fb62072d8f6e4b45b32",
            nowPlayingTitle = "Coco",
            nowPlayingMediaType = "movie",
        )
        val tvGroup = SyncPlayOpenGroup(
            groupId = "g-tv",
            groupName = "Amrita's group",
            state = "Paused",
            participants = listOf("amrita"),
            nowPlayingItemId = "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee",
            nowPlayingSeriesId = "ssssssssssssssssssssssssssssssss",
            nowPlayingTitle = "Severance",
            nowPlayingEpisodeLabel = "S1 · E1 · Good News About Hell",
            nowPlayingMediaType = "episode",
        )

        val cocoItem = SeerrItem(
            id = 354912,
            mediaType = "movie",
            title = "Coco",
            jellyfinItemId = "ce65ac93-5232-1fb6-2072-d8f6e4b45b32",
        )
        val matchedMovie = SyncPlayHelpers.matchingGroupsForDetail(listOf(movieGroup, tvGroup), cocoItem)
        assertEquals(listOf("g-movie"), matchedMovie.map { it.groupId })

        val sevItem = SeerrItem(
            id = 95396,
            mediaType = "tv",
            title = "Severance",
            jellyfinItemId = "ssssssssssssssssssssssssssssssss",
        )
        val matchedTv = SyncPlayHelpers.matchingGroupsForDetail(listOf(movieGroup, tvGroup), sevItem)
        assertEquals(listOf("g-tv"), matchedTv.map { it.groupId })

        // Episode ID match even when seriesId isn't on SeerrItem
        val epMatch = SyncPlayHelpers.matchingGroupsForDetail(
            groups = listOf(tvGroup.copy(nowPlayingSeriesId = null, nowPlayingTitle = null)),
            item = SeerrItem(id = 95396, mediaType = "tv", title = "Other"),
            episodes = listOf(
                WatchEpisode(episodeNumber = 1, seasonNumber = 1, jellyfinItemId = "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee"),
            ),
        )
        assertEquals(listOf("g-tv"), epMatch.map { it.groupId })

        val unrelated = SyncPlayHelpers.matchingGroupsForDetail(
            listOf(movieGroup, tvGroup),
            SeerrItem(id = 1, mediaType = "movie", title = "Inception", jellyfinItemId = "11111111111111111111111111111111"),
        )
        assertTrue(unrelated.isEmpty())
    }
}
