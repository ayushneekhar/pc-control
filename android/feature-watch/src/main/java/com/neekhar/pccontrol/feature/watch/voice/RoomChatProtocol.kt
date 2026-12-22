package com.neekhar.pccontrol.feature.watch.voice

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.net.URLEncoder
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

/**
 * Preset quick reactions matching Watch Together desktop `shared/voice.ts` (`VOICE_REACTIONS`)
 * so Android reactions render identically on partner's mpv HUD and desktop app.
 */
enum class RoomReactionId(
    val wire: String,
    val emoji: String,
    val label: String,
) {
    LAUGH("laugh", "\uD83D\uDE02", "Haha"),
    HEART("heart", "\u2764\uFE0F", "Love"),
    WOW("wow", "\uD83D\uDE2E", "Whoa"),
    CLAP("clap", "\uD83D\uDC4F", "Nice"),
    FIRE("fire", "\uD83D\uDD25", "Fire"),
    ;

    companion object {
        fun fromWire(raw: String?): RoomReactionId? {
            val clean = raw?.trim()?.lowercase(Locale.US) ?: return null
            return entries.firstOrNull { it.wire == clean }
        }
    }
}

data class ResolvedRoomReaction(
    val reactionId: RoomReactionId?,
    val emoji: String,
    val label: String,
)

enum class RoomChannelStatus {
    IDLE,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
}

enum class RoomChatDeliveryStatus {
    SENDING,
    SENT,
    FAILED,
}

sealed interface RoomChannelServerMessage {
    data class Welcome(
        val peerId: String,
        val roomId: String,
    ) : RoomChannelServerMessage

    data class Chat(
        val id: String,
        val peerId: String,
        val userId: String,
        val userName: String,
        val text: String,
        val sentAt: String,
        val clientMsgId: String? = null,
    ) : RoomChannelServerMessage

    data class ChatAck(
        val clientMsgId: String,
        val id: String,
        val sentAt: String,
    ) : RoomChannelServerMessage

    data class Reaction(
        val peerId: String,
        val userId: String,
        val userName: String,
        val reactionId: RoomReactionId? = null,
        val emoji: String,
        val label: String,
        val sentAt: String,
    ) : RoomChannelServerMessage

    data class Error(
        val message: String,
        val clientMsgId: String? = null,
    ) : RoomChannelServerMessage

    data object Pong : RoomChannelServerMessage
}

sealed interface RoomChatEntry {
    val key: String
    val userName: String
    val sentAt: String
    val fromSelf: Boolean

    data class Message(
        override val key: String,
        val serverId: String? = null,
        val clientMsgId: String? = null,
        override val userName: String,
        val text: String,
        override val sentAt: String,
        override val fromSelf: Boolean,
        val status: RoomChatDeliveryStatus = RoomChatDeliveryStatus.SENT,
    ) : RoomChatEntry

    data class Reaction(
        override val key: String,
        override val userName: String,
        val reactionId: RoomReactionId? = null,
        val emoji: String,
        val label: String,
        override val sentAt: String,
        override val fromSelf: Boolean,
    ) : RoomChatEntry
}

data class RoomChatPreview(
    val id: String,
    val senderName: String,
    val text: String,
    val emoji: String? = null,
    val isReaction: Boolean = false,
)

data class RoomChatUiState(
    val status: RoomChannelStatus = RoomChannelStatus.IDLE,
    val roomId: String? = null,
    val roomName: String? = null,
    val myPeerId: String? = null,
    val selfUserName: String = "ayush",
    val entries: List<RoomChatEntry> = emptyList(),
    val unreadCount: Int = 0,
    val isOpen: Boolean = false,
    val transientPreview: RoomChatPreview? = null,
    val error: String? = null,
) {
    val isConnected: Boolean
        get() = status == RoomChannelStatus.CONNECTED

    val isActive: Boolean
        get() = !roomId.isNullOrBlank() && status != RoomChannelStatus.IDLE
}

/**
 * Wire protocol parser, encoder, normalizer, and URL builder matching Watch Together
 * `shared/room-chat.ts`, `shared/voice.ts`, and `server/src/voice.ts` (`/api/room/ws`).
 */
object RoomChatProtocol {
    const val ROOM_CHANNEL_WS_PATH = "/api/room/ws"
    const val ROOM_CHAT_MAX_CHARS = 500
    const val MAX_REACTION_EMOJI_BYTES = 16
    const val MAX_DEVICE_NAME_LENGTH = 64
    const val DEFAULT_DEVICE_NAME = "Watch Together"

    val ROOM_CLIENT_ID_REGEX = Regex("^[A-Za-z0-9_-]{8,64}$")
    val ROOM_CHAT_CLIENT_MSG_ID_REGEX = Regex("^[A-Za-z0-9_-]{1,64}$")

    private val LINE_BREAK_OR_TAB_REGEX = Regex("[\r\n\t\u2028\u2029]+")
    private val CONTROL_CHAR_REGEX = Regex("[\u0000-\u001F\u007F-\u009F]")
    private val MULTI_SPACE_REGEX = Regex(" {2,}")
    private val VARIATION_SELECTOR_REGEX = Regex("\uFE0F")

    private val TIME_FORMATTER_24H = DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault())
    private val TIME_FORMATTER_12H = DateTimeFormatter.ofPattern("h:mm a", Locale.getDefault())

    val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
        explicitNulls = false
    }

    /**
     * Collapse whitespace/newlines, drop control characters, trim, and cap at
     * [ROOM_CHAT_MAX_CHARS] Unicode code points. Returns null for empty or blank input.
     */
    fun normalizeChatText(raw: String?): String? {
        if (raw == null) return null
        val cleaned = raw
            .replace(LINE_BREAK_OR_TAB_REGEX, " ")
            .replace(CONTROL_CHAR_REGEX, "")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
        if (cleaned.isEmpty()) return null
        val codePoints = cleaned.codePointCount(0, cleaned.length)
        if (codePoints <= ROOM_CHAT_MAX_CHARS) return cleaned
        val endIdx = cleaned.offsetByCodePoints(0, ROOM_CHAT_MAX_CHARS)
        return cleaned.substring(0, endIdx).trimEnd().takeIf { it.isNotEmpty() }
    }

    fun normalizeClientId(raw: String?): String? {
        val trimmed = raw?.trim() ?: return null
        return if (ROOM_CLIENT_ID_REGEX.matches(trimmed)) trimmed else null
    }

    fun normalizeClientMsgId(raw: String?): String? {
        val trimmed = raw?.trim() ?: return null
        return if (ROOM_CHAT_CLIENT_MSG_ID_REGEX.matches(trimmed)) trimmed else null
    }

    fun normalizeDeviceName(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return DEFAULT_DEVICE_NAME
        return trimmed.take(MAX_DEVICE_NAME_LENGTH)
    }

    fun generateClientId(): String =
        "pcc-${UUID.randomUUID().toString().replace("-", "").take(24)}"

    fun generateClientMsgId(): String =
        UUID.randomUUID().toString().replace("-", "").take(32)

    fun normalizeReactionEmoji(raw: String?): String? {
        if (raw == null) return null
        for (ch in raw) {
            val code = ch.code
            if (code < 0x20 || code == 0x7F) return null
        }
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.toByteArray(Charsets.UTF_8).size > MAX_REACTION_EMOJI_BYTES) return null
        return trimmed
    }

    fun resolveReaction(
        reactionIdRaw: String? = null,
        emojiRaw: String? = null,
    ): ResolvedRoomReaction? {
        val byId = RoomReactionId.fromWire(reactionIdRaw)
        if (byId != null) {
            return ResolvedRoomReaction(
                reactionId = byId,
                emoji = byId.emoji,
                label = byId.label,
            )
        }
        val emoji = normalizeReactionEmoji(emojiRaw) ?: return null
        val stripped = emoji.replace(VARIATION_SELECTOR_REGEX, "")
        val byEmoji = RoomReactionId.entries.firstOrNull { preset ->
            preset.emoji == emoji || preset.emoji.replace(VARIATION_SELECTOR_REGEX, "") == stripped
        }
        if (byEmoji != null) {
            return ResolvedRoomReaction(
                reactionId = byEmoji,
                emoji = byEmoji.emoji,
                label = byEmoji.label,
            )
        }
        return ResolvedRoomReaction(
            reactionId = null,
            emoji = emoji,
            label = "",
        )
    }

    /**
     * Derive the Watch Together companion server `/api/room/ws` base URL from the same
     * bootstrap config used by `VoiceChatManager` (`voiceSignalingUrl` or `jellyfinUrl`).
     */
    fun deriveRoomChannelBaseUrl(
        jellyfinUrl: String,
        explicitVoiceUrl: String? = null,
        explicitRoomUrl: String? = null,
    ): String {
        val explicitRoom = explicitRoomUrl?.trim().orEmpty()
        if (explicitRoom.isNotEmpty()) return normalizeWsScheme(explicitRoom)

        val explicitVoice = explicitVoiceUrl?.trim().orEmpty()
        if (explicitVoice.isNotEmpty()) {
            val uri = runCatching { URI(explicitVoice) }.getOrNull()
            val host = uri?.host?.takeIf { it.isNotBlank() }
            if (uri != null && host != null) {
                val scheme = when (uri.scheme?.lowercase(Locale.US)) {
                    "https", "wss" -> "wss"
                    else -> "ws"
                }
                val hostPart = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
                val portPart = if (uri.port > 0) ":${uri.port}" else ""
                return "$scheme://$hostPart$portPart$ROOM_CHANNEL_WS_PATH"
            }
            if (explicitVoice.contains("/api/voice/ws")) {
                return normalizeWsScheme(explicitVoice.replace("/api/voice/ws", ROOM_CHANNEL_WS_PATH))
            }
        }

        val cleanJf = jellyfinUrl.trim().trimEnd('/')
        if (cleanJf.isEmpty()) return ""
        val uri = runCatching { URI(cleanJf) }.getOrNull() ?: return ""
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return ""
        val scheme = if (uri.scheme.equals("https", ignoreCase = true) || uri.scheme.equals("wss", ignoreCase = true)) {
            "wss"
        } else {
            "ws"
        }
        val hostPart = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
        return "$scheme://$hostPart:8925$ROOM_CHANNEL_WS_PATH"
    }

    private fun normalizeWsScheme(url: String): String = when {
        url.startsWith("https://", ignoreCase = true) -> "wss://" + url.substring("https://".length)
        url.startsWith("http://", ignoreCase = true) -> "ws://" + url.substring("http://".length)
        else -> url
    }

    fun buildRoomChannelWebSocketUrl(
        baseRoomUrl: String,
        roomId: String,
        token: String,
        deviceName: String,
        clientId: String? = null,
    ): String {
        val cleanBase = normalizeWsScheme(baseRoomUrl.trim().trimEnd('?', '&'))
        val sep = if (cleanBase.contains('?')) '&' else '?'
        val encRoom = encodeQueryParam(roomId.trim())
        val encToken = encodeQueryParam(token.trim())
        val encDevice = encodeQueryParam(normalizeDeviceName(deviceName))
        val validClientId = normalizeClientId(clientId)
        val clientPart = if (validClientId != null) "&clientId=${encodeQueryParam(validClientId)}" else ""
        return "$cleanBase${sep}roomId=$encRoom&token=$encToken&deviceName=$encDevice$clientPart"
    }

    private fun encodeQueryParam(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    fun parseServerMessage(rawText: String): RoomChannelServerMessage? {
        val root = runCatching { json.parseToJsonElement(rawText).jsonObject }.getOrNull() ?: return null
        val type = root["type"]?.jsonPrimitive?.contentOrNull?.trim() ?: return null
        return when (type) {
            "welcome" -> {
                val peerId = root["peerId"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val roomId = root["roomId"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (peerId.isEmpty() || roomId.isEmpty()) return null
                RoomChannelServerMessage.Welcome(peerId = peerId, roomId = roomId)
            }

            "chat" -> {
                val id = root["id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val peerId = root["peerId"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val userId = root["userId"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val userName = root["userName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val text = normalizeChatText(root["text"]?.jsonPrimitive?.contentOrNull) ?: return null
                val sentAt = root["sentAt"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val clientMsgId = normalizeClientMsgId(root["clientMsgId"]?.jsonPrimitive?.contentOrNull)
                if (id.isEmpty()) return null
                RoomChannelServerMessage.Chat(
                    id = id,
                    peerId = peerId,
                    userId = userId,
                    userName = userName,
                    text = text,
                    sentAt = sentAt,
                    clientMsgId = clientMsgId,
                )
            }

            "chat-ack" -> {
                val clientMsgId = normalizeClientMsgId(root["clientMsgId"]?.jsonPrimitive?.contentOrNull) ?: return null
                val id = root["id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val sentAt = root["sentAt"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (id.isEmpty()) return null
                RoomChannelServerMessage.ChatAck(
                    clientMsgId = clientMsgId,
                    id = id,
                    sentAt = sentAt,
                )
            }

            "reaction" -> {
                val peerId = root["peerId"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val userId = root["userId"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val userName = root["userName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val resolved = resolveReaction(
                    reactionIdRaw = root["reactionId"]?.jsonPrimitive?.contentOrNull,
                    emojiRaw = root["emoji"]?.jsonPrimitive?.contentOrNull,
                ) ?: return null
                val sentAt = root["sentAt"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                RoomChannelServerMessage.Reaction(
                    peerId = peerId,
                    userId = userId,
                    userName = userName,
                    reactionId = resolved.reactionId,
                    emoji = resolved.emoji,
                    label = resolved.label,
                    sentAt = sentAt,
                )
            }

            "error" -> {
                val msg = root["message"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val clientMsgId = normalizeClientMsgId(root["clientMsgId"]?.jsonPrimitive?.contentOrNull)
                RoomChannelServerMessage.Error(
                    message = msg.ifBlank { "Room channel error" },
                    clientMsgId = clientMsgId,
                )
            }

            "pong" -> RoomChannelServerMessage.Pong
            else -> null
        }
    }

    fun encodeChatMessage(text: String, clientMsgId: String): String =
        buildJsonObject {
            put("type", "chat")
            put("text", text)
            put("clientMsgId", clientMsgId)
        }.toString()

    fun encodeReactionMessage(reaction: RoomReactionId): String =
        buildJsonObject {
            put("type", "reaction")
            put("reactionId", reaction.wire)
            put("emoji", reaction.emoji)
        }.toString()

    fun encodePingMessage(): String =
        buildJsonObject {
            put("type", "ping")
        }.toString()

    fun formatChatTime(
        isoTimestamp: String,
        is24Hour: Boolean = false,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): String {
        val clean = isoTimestamp.trim()
        if (clean.isEmpty()) return ""
        val instant = runCatching { Instant.parse(clean) }.getOrNull() ?: return ""
        val formatter = if (is24Hour) TIME_FORMATTER_24H else TIME_FORMATTER_12H
        return runCatching { formatter.format(instant.atZone(zoneId)) }.getOrDefault("")
    }
}
