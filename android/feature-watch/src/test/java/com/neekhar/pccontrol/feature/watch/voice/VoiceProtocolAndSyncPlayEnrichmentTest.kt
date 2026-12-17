package com.neekhar.pccontrol.feature.watch.voice

import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayGroupsResponse
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayHelpers
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayOpenGroup
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayParticipantDevice
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlaySessionBootstrapResponse
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayWireParser
import com.neekhar.pccontrol.feature.watch.syncplay.VoicePeerInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceProtocolAndSyncPlayEnrichmentTest {

    @Test
    fun `shouldInitiateOffer uses lexicographical peerId comparison deterministically`() {
        assertTrue(VoiceProtocol.shouldInitiateOffer("peer-b", "peer-a"))
        assertFalse(VoiceProtocol.shouldInitiateOffer("peer-a", "peer-b"))
        assertFalse(VoiceProtocol.shouldInitiateOffer("peer-a", "peer-a"))
        assertFalse(VoiceProtocol.shouldInitiateOffer("", "peer-a"))
        assertFalse(VoiceProtocol.shouldInitiateOffer("peer-a", ""))
        assertTrue(VoiceProtocol.shouldInitiateOffer("z-99", "a-10"))
    }

    @Test
    fun `buildSignalingWebSocketUrl encodes roomId, token, and deviceName cleanly`() {
        val url = VoiceProtocol.buildSignalingWebSocketUrl(
            baseSignalingUrl = "wss://laptop.tail.ts.net:8925/api/voice/ws",
            roomId = "grp-123",
            token = "tok+abc/def",
            deviceName = "Galaxy S23 Ultra",
        )
        assertEquals(
            "wss://laptop.tail.ts.net:8925/api/voice/ws?roomId=grp-123&token=tok%2Babc%2Fdef&deviceName=Galaxy%20S23%20Ultra",
            url,
        )
    }

    @Test
    fun `parses all Watch Together server voice WebSocket message types`() {
        val welcomeRaw = """
            {
              "type": "welcome",
              "peerId": "peer-ayush",
              "roomId": "grp-1",
              "peers": [
                {
                  "peerId": "peer-amrita",
                  "userId": "uid-amrita",
                  "userName": "amrita",
                  "deviceName": "Watch Together",
                  "muted": false,
                  "speaking": true,
                  "joinedAt": 1733900000000
                }
              ]
            }
        """.trimIndent()
        val welcome = VoiceProtocol.parseServerMessage(welcomeRaw) as VoiceServerMessage.Welcome
        assertEquals("peer-ayush", welcome.peerId)
        assertEquals("grp-1", welcome.roomId)
        assertEquals(1, welcome.peers.size)
        assertEquals("amrita", welcome.peers[0].userName)
        assertTrue(welcome.peers[0].speaking)
        assertEquals("1733900000000", welcome.peers[0].joinedAtText)

        val joinedRaw = """{"type":"peer-joined","peer":{"peerId":"peer-2","userId":"u2","userName":"amrita","deviceName":"Mac","muted":true,"speaking":false,"joinedAt":"2026-12-11T18:00:00Z"}}"""
        val joined = VoiceProtocol.parseServerMessage(joinedRaw) as VoiceServerMessage.PeerJoined
        assertEquals("peer-2", joined.peer.peerId)
        assertTrue(joined.peer.muted)
        assertEquals("2026-12-11T18:00:00Z", joined.peer.joinedAtText)

        val left = VoiceProtocol.parseServerMessage("""{"type":"peer-left","peerId":"peer-2"}""") as VoiceServerMessage.PeerLeft
        assertEquals("peer-2", left.peerId)

        val state = VoiceProtocol.parseServerMessage("""{"type":"peer-state","peerId":"peer-2","muted":false,"speaking":true}""") as VoiceServerMessage.PeerState
        assertEquals("peer-2", state.peerId)
        assertFalse(state.muted)
        assertTrue(state.speaking)

        val offer = VoiceProtocol.parseServerMessage("""{"type":"signal","fromPeerId":"peer-2","signalType":"offer","sdp":"v=0..."}""") as VoiceServerMessage.Signal
        assertEquals("peer-2", offer.fromPeerId)
        assertEquals(VoiceSignalType.OFFER, offer.signalType)
        assertEquals("v=0...", offer.sdp)

        val ice = VoiceProtocol.parseServerMessage("""{"type":"signal","fromPeerId":"peer-2","signalType":"ice-candidate","candidate":{"candidate":"candidate:1 1 udp 2122260223 100.64.0.2 51234 typ host","sdpMid":"0","sdpMLineIndex":0}}""") as VoiceServerMessage.Signal
        assertEquals(VoiceSignalType.ICE_CANDIDATE, ice.signalType)
        assertEquals("0", ice.candidate?.sdpMid)
        assertEquals(0, ice.candidate?.sdpMLineIndex)
        assertTrue(ice.candidate?.candidate?.contains("typ host") == true)

        val err = VoiceProtocol.parseServerMessage("""{"type":"error","message":"Unauthorized"}""") as VoiceServerMessage.Error
        assertEquals("Unauthorized", err.message)

        assertEquals(VoiceServerMessage.Pong, VoiceProtocol.parseServerMessage("""{"type":"pong"}"""))
        assertNull(VoiceProtocol.parseServerMessage("""{"type":"unknown"}"""))
        assertNull(VoiceProtocol.parseServerMessage("not-json"))
    }

    @Test
    fun `encodes client voice signaling messages matching wire schema`() {
        val stateJson = VoiceProtocol.encodeStateMessage(muted = true, speaking = false)
        assertTrue(stateJson.contains("\"type\":\"state\""))
        assertTrue(stateJson.contains("\"muted\":true"))
        assertTrue(stateJson.contains("\"speaking\":false"))

        val offerJson = VoiceProtocol.encodeOfferMessage(toPeerId = "peer-amrita", sdp = "v=0")
        assertTrue(offerJson.contains("\"toPeerId\":\"peer-amrita\""))
        assertTrue(offerJson.contains("\"signalType\":\"offer\""))
        assertTrue(offerJson.contains("\"sdp\":\"v=0\""))

        val answerJson = VoiceProtocol.encodeAnswerMessage(toPeerId = "peer-amrita", sdp = "v=0-ans")
        assertTrue(answerJson.contains("\"signalType\":\"answer\""))

        val iceJson = VoiceProtocol.encodeIceCandidateMessage(
            toPeerId = "peer-amrita",
            candidate = VoiceIceCandidateDto(candidate = "candidate:1", sdpMid = "0", sdpMLineIndex = 0),
        )
        assertTrue(iceJson.contains("\"signalType\":\"ice-candidate\""))
        assertTrue(iceJson.contains("\"sdpMid\":\"0\""))
        assertTrue(iceJson.contains("\"sdpMLineIndex\":0"))

        assertEquals("""{"type":"ping"}""", VoiceProtocol.encodePingMessage())
    }

    @Test
    fun `nextRoute cycles cleanly through available audio routes`() {
        val withBt = listOf(VoiceAudioRoute.BLUETOOTH, VoiceAudioRoute.SPEAKER, VoiceAudioRoute.EARPIECE)
        assertEquals(VoiceAudioRoute.SPEAKER, VoiceProtocol.nextRoute(VoiceAudioRoute.BLUETOOTH, withBt))
        assertEquals(VoiceAudioRoute.EARPIECE, VoiceProtocol.nextRoute(VoiceAudioRoute.SPEAKER, withBt))
        assertEquals(VoiceAudioRoute.BLUETOOTH, VoiceProtocol.nextRoute(VoiceAudioRoute.EARPIECE, withBt))
    }

    @Test
    fun `deserializes enriched SyncPlay groups and backwards-compatible payloads`() {
        // Legacy payload missing new fields still deserializes with safe defaults
        val legacyJson = """{"groups":[{"groupId":"g1","groupName":"Room","state":"Playing","participants":["amrita"]}]}"""
        val legacy = SyncPlayWireParser.json.decodeFromString(SyncPlayGroupsResponse.serializer(), legacyJson)
        assertEquals(1, legacy.groups.size)
        assertFalse(legacy.groups[0].includesCurrentUser)
        assertTrue(legacy.groups[0].participantDevices.isEmpty())
        assertTrue(legacy.groups[0].voicePeers.isEmpty())

        // Enriched payload with projector device & voice peer
        val enrichedJson = """
            {
              "groups": [
                {
                  "groupId": "g2",
                  "groupName": "Movie Night",
                  "state": "Playing",
                  "participants": ["ayush", "amrita"],
                  "includesCurrentUser": true,
                  "participantDevices": [
                    {"userName": "ayush", "deviceName": "Lumio Arc 7", "client": "Projector TV", "sessionId": "sess-proj", "isProjector": true},
                    {"userName": "amrita", "deviceName": "MacBook", "client": "Watch Together", "sessionId": "sess-mac", "isProjector": false}
                  ],
                  "voicePeers": [
                    {"peerId": "p1", "userId": "u-amrita", "userName": "amrita", "deviceName": "Watch Together", "muted": false, "speaking": true, "joinedAt": 1733900000000}
                  ],
                  "nowPlayingItemId": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                  "nowPlayingTitle": "Severance",
                  "nowPlayingEpisodeLabel": "S1 · E1 · Pilot",
                  "nowPlayingMediaType": "episode"
                }
              ]
            }
        """.trimIndent()
        val enriched = SyncPlayWireParser.json.decodeFromString(SyncPlayGroupsResponse.serializer(), enrichedJson)
        val group = enriched.groups[0]
        assertTrue(group.includesCurrentUser)
        assertTrue(group.hasProjectorParticipant)
        assertEquals("Ayush · Projector", SyncPlayHelpers.formatParticipantWithDevice("ayush", group.participantDevices))
        assertEquals("Amrita", SyncPlayHelpers.formatParticipantWithDevice("amrita", group.participantDevices))
        assertEquals("Amrita in voice", SyncPlayHelpers.formatVoicePresenceLabel(group.voicePeers))

        // TV session matcher matches by sessionId, projector device, or itemId
        val matchedBySession = SyncPlayHelpers.findGroupForTvSession(
            groups = enriched.groups,
            sessionId = "sess-proj",
        )
        assertEquals("g2", matchedBySession?.groupId)

        val matchedByItem = SyncPlayHelpers.findGroupForTvSession(
            groups = enriched.groups,
            nowPlayingItemId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa",
        )
        assertEquals("g2", matchedByItem?.groupId)

        // Session bootstrap response deserializes voiceSignalingUrl & derives fallback
        val sessJson = """{"jellyfinUrl":"https://laptop.tail.ts.net:8920","voiceSignalingUrl":"wss://laptop.tail.ts.net:8925/api/voice/ws","accessToken":"tok","userId":"u1","userName":"ayush","deviceId":"d1","deviceName":"S23"}"""
        val sess = SyncPlayWireParser.json.decodeFromString(SyncPlaySessionBootstrapResponse.serializer(), sessJson)
        assertEquals("wss://laptop.tail.ts.net:8925/api/voice/ws", sess.voiceSignalingUrl)
        assertEquals(
            "wss://laptop.tail.ts.net:8925/api/voice/ws",
            SyncPlayHelpers.deriveVoiceSignalingUrl("https://laptop.tail.ts.net:8920", null),
        )
        assertEquals(
            "ws://127.0.0.1:8925/api/voice/ws",
            SyncPlayHelpers.deriveVoiceSignalingUrl("http://127.0.0.1:8096", ""),
        )
        assertNotNull(
            SyncPlayHelpers.findGroupForTvSession(
                groups = listOf(
                    SyncPlayOpenGroup(
                        groupId = "g3",
                        participants = listOf("ayush"),
                        includesCurrentUser = true,
                        participantDevices = listOf(
                            SyncPlayParticipantDevice(userName = "ayush", deviceName = "Lumio Arc 7", isProjector = true),
                        ),
                        voicePeers = listOf(VoicePeerInfo(peerId = "p9", userName = "amrita")),
                    ),
                ),
                deviceName = "Lumio Arc 7",
            ),
        )
    }
}
