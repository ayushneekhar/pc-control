package com.neekhar.pccontrol.feature.watch.voice

import com.neekhar.pccontrol.feature.watch.syncplay.VoicePeerInfo
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URLEncoder

enum class VoiceSignalType(val wire: String) {
    OFFER("offer"),
    ANSWER("answer"),
    ICE_CANDIDATE("ice-candidate");

    companion object {
        fun fromWire(raw: String?): VoiceSignalType? = when (raw?.trim()?.lowercase()) {
            "offer" -> OFFER
            "answer" -> ANSWER
            "ice-candidate" -> ICE_CANDIDATE
            else -> null
        }
    }
}

@Serializable
data class VoiceIceCandidateDto(
    val candidate: String = "",
    val sdpMid: String? = null,
    val sdpMLineIndex: Int? = null,
)

sealed interface VoiceServerMessage {
    data class Welcome(
        val peerId: String,
        val roomId: String,
        val peers: List<VoicePeerInfo>,
    ) : VoiceServerMessage

    data class PeerJoined(
        val peer: VoicePeerInfo,
    ) : VoiceServerMessage

    data class PeerLeft(
        val peerId: String,
    ) : VoiceServerMessage

    data class PeerState(
        val peerId: String,
        val muted: Boolean,
        val speaking: Boolean,
    ) : VoiceServerMessage

    data class Signal(
        val fromPeerId: String,
        val signalType: VoiceSignalType,
        val sdp: String? = null,
        val candidate: VoiceIceCandidateDto? = null,
    ) : VoiceServerMessage

    data class Error(
        val message: String,
    ) : VoiceServerMessage

    data object Pong : VoiceServerMessage
}

enum class VoiceConnectionState {
    IDLE,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    ERROR,
}

enum class VoiceAudioRoute(val label: String) {
    BLUETOOTH("Bluetooth"),
    WIRED_HEADSET("Headset"),
    SPEAKER("Speaker"),
    EARPIECE("Earpiece"),
}

data class VoiceCallUiState(
    val connectionState: VoiceConnectionState = VoiceConnectionState.IDLE,
    val roomId: String? = null,
    val roomName: String? = null,
    val myPeerId: String? = null,
    val selfUserName: String = "ayush",
    val peers: List<VoicePeerInfo> = emptyList(),
    val isMuted: Boolean = false,
    val isLocalSpeaking: Boolean = false,
    val activeRoute: VoiceAudioRoute = VoiceAudioRoute.SPEAKER,
    val availableRoutes: List<VoiceAudioRoute> = listOf(VoiceAudioRoute.SPEAKER, VoiceAudioRoute.EARPIECE),
    val error: String? = null,
    val connectedSinceMs: Long? = null,
) {
    val isActive: Boolean
        get() = roomId != null && (
            connectionState == VoiceConnectionState.CONNECTING ||
                connectionState == VoiceConnectionState.CONNECTED ||
                connectionState == VoiceConnectionState.RECONNECTING
            )

    fun isInRoom(targetRoomId: String?): Boolean =
        isActive && !targetRoomId.isNullOrBlank() && roomId == targetRoomId

    val speakingPeers: List<VoicePeerInfo>
        get() = peers.filter { it.speaking && !it.muted }
}

/**
 * Wire protocol parser, encoder, URL builder, and deterministic WebRTC initiator helper
 * matching Watch Together `server/src/voice.ts` exactly.
 */
object VoiceProtocol {
    val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
        explicitNulls = false
    }

    /**
     * Deterministic WebRTC offer initiator: between [myPeerId] and [remotePeerId],
     * the lexicographically greater peerId creates and sends the SDP offer.
     */
    fun shouldInitiateOffer(myPeerId: String, remotePeerId: String): Boolean {
        val mine = myPeerId.trim()
        val remote = remotePeerId.trim()
        if (mine.isEmpty() || remote.isEmpty() || mine == remote) return false
        return mine > remote
    }

    fun buildSignalingWebSocketUrl(
        baseSignalingUrl: String,
        roomId: String,
        token: String,
        deviceName: String,
        clientId: String? = null,
    ): String {
        val cleanBase = baseSignalingUrl.trim().trimEnd('?', '&')
        val sep = if (cleanBase.contains('?')) '&' else '?'
        val encRoom = encodeQueryParam(roomId.trim())
        val encToken = encodeQueryParam(token.trim())
        val encDevice = encodeQueryParam(deviceName.trim().ifBlank { "Android" })
        val validClientId = RoomChatProtocol.normalizeClientId(clientId)
        val clientPart = if (validClientId != null) "&clientId=${encodeQueryParam(validClientId)}" else ""
        return "$cleanBase${sep}roomId=$encRoom&token=$encToken&deviceName=$encDevice$clientPart"
    }

    private fun encodeQueryParam(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    fun parseServerMessage(rawText: String): VoiceServerMessage? {
        val root = runCatching { json.parseToJsonElement(rawText).jsonObject }.getOrNull() ?: return null
        val type = root["type"]?.jsonPrimitive?.contentOrNull?.trim() ?: return null
        return when (type) {
            "welcome" -> {
                val peerId = root["peerId"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val roomId = root["roomId"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (peerId.isEmpty() || roomId.isEmpty()) return null
                val peersEl = root["peers"]
                val peers = if (peersEl != null) {
                    runCatching {
                        json.decodeFromJsonElement(ListSerializer(VoicePeerInfo.serializer()), peersEl)
                    }.getOrDefault(emptyList())
                } else {
                    emptyList()
                }
                VoiceServerMessage.Welcome(
                    peerId = peerId,
                    roomId = roomId,
                    peers = peers.filter { it.peerId.isNotBlank() },
                )
            }

            "peer-joined" -> {
                val peerEl = root["peer"] ?: return null
                val peer = runCatching {
                    json.decodeFromJsonElement(VoicePeerInfo.serializer(), peerEl)
                }.getOrNull() ?: return null
                if (peer.peerId.isBlank()) return null
                VoiceServerMessage.PeerJoined(peer)
            }

            "peer-left" -> {
                val peerId = root["peerId"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (peerId.isEmpty()) return null
                VoiceServerMessage.PeerLeft(peerId)
            }

            "peer-state" -> {
                val peerId = root["peerId"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (peerId.isEmpty()) return null
                val muted = root["muted"]?.jsonPrimitive?.booleanOrNull ?: false
                val speaking = root["speaking"]?.jsonPrimitive?.booleanOrNull ?: false
                VoiceServerMessage.PeerState(peerId = peerId, muted = muted, speaking = speaking)
            }

            "signal" -> {
                val fromPeerId = root["fromPeerId"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val signalType = VoiceSignalType.fromWire(root["signalType"]?.jsonPrimitive?.contentOrNull)
                    ?: return null
                if (fromPeerId.isEmpty()) return null
                val sdp = root["sdp"]?.jsonPrimitive?.contentOrNull
                val candidateObj = root["candidate"] as? JsonObject
                val candidate = candidateObj?.let { obj ->
                    val candStr = obj["candidate"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (candStr.isEmpty()) {
                        null
                    } else {
                        VoiceIceCandidateDto(
                            candidate = candStr,
                            sdpMid = obj["sdpMid"]?.jsonPrimitive?.contentOrNull,
                            sdpMLineIndex = obj["sdpMLineIndex"]?.jsonPrimitive?.intOrNull,
                        )
                    }
                }
                VoiceServerMessage.Signal(
                    fromPeerId = fromPeerId,
                    signalType = signalType,
                    sdp = sdp,
                    candidate = candidate,
                )
            }

            "error" -> {
                val msg = root["message"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                VoiceServerMessage.Error(msg.ifBlank { "Voice signaling error" })
            }

            "pong" -> VoiceServerMessage.Pong
            else -> null
        }
    }

    fun encodeStateMessage(muted: Boolean, speaking: Boolean): String =
        buildJsonObject {
            put("type", "state")
            put("muted", muted)
            put("speaking", speaking)
        }.toString()

    fun encodeOfferMessage(toPeerId: String, sdp: String): String =
        buildJsonObject {
            put("type", "signal")
            put("toPeerId", toPeerId)
            put("signalType", VoiceSignalType.OFFER.wire)
            put("sdp", sdp)
        }.toString()

    fun encodeAnswerMessage(toPeerId: String, sdp: String): String =
        buildJsonObject {
            put("type", "signal")
            put("toPeerId", toPeerId)
            put("signalType", VoiceSignalType.ANSWER.wire)
            put("sdp", sdp)
        }.toString()

    fun encodeIceCandidateMessage(toPeerId: String, candidate: VoiceIceCandidateDto): String =
        buildJsonObject {
            put("type", "signal")
            put("toPeerId", toPeerId)
            put("signalType", VoiceSignalType.ICE_CANDIDATE.wire)
            put(
                "candidate",
                buildJsonObject {
                    put("candidate", candidate.candidate)
                    candidate.sdpMid?.let { put("sdpMid", it) }
                    candidate.sdpMLineIndex?.let { put("sdpMLineIndex", it) }
                },
            )
        }.toString()

    fun encodePingMessage(): String =
        buildJsonObject {
            put("type", "ping")
        }.toString()

    fun nextRoute(current: VoiceAudioRoute, available: List<VoiceAudioRoute>): VoiceAudioRoute {
        val unique = available.distinct()
        if (unique.size <= 1) return unique.firstOrNull() ?: current
        val idx = unique.indexOf(current)
        return if (idx < 0) unique.first() else unique[(idx + 1) % unique.size]
    }
}
