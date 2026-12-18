package com.neekhar.pccontrol.feature.watch.syncplay

import com.neekhar.pccontrol.feature.seerr.SeerrItem
import com.neekhar.pccontrol.feature.seerr.WatchEpisode
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Locale

// ------------------------------------------------------------------ pc-api bootstrap & discovery DTOs

@Serializable
data class SyncPlaySessionBootstrapRequest(
    val deviceId: String,
    val deviceName: String,
    val forceRefresh: Boolean = false,
)

@Serializable
data class SyncPlaySessionBootstrapResponse(
    val jellyfinUrl: String = "",
    val voiceSignalingUrl: String = "",
    val accessToken: String = "",
    val userId: String = "",
    val userName: String = "ayush",
    val deviceId: String = "",
    val deviceName: String = "",
)

@Serializable
data class SyncPlayParticipantDevice(
    val userName: String = "",
    val deviceName: String = "",
    val client: String = "",
    val sessionId: String = "",
    val isProjector: Boolean = false,
)

@Serializable
data class VoicePeerInfo(
    val peerId: String = "",
    val userId: String = "",
    val userName: String = "",
    val deviceName: String = "",
    val muted: Boolean = false,
    val speaking: Boolean = false,
    val joinedAt: JsonPrimitive? = null,
) {
    val joinedAtText: String
        get() = joinedAt?.contentOrNull.orEmpty()
}

@Serializable
data class SyncPlayOpenGroup(
    val groupId: String = "",
    val groupName: String = "",
    val state: String = "Idle",
    val participants: List<String> = emptyList(),
    val includesCurrentUser: Boolean = false,
    val participantDevices: List<SyncPlayParticipantDevice> = emptyList(),
    val voicePeers: List<VoicePeerInfo> = emptyList(),
    val lastUpdatedAt: String = "",
    val nowPlayingItemId: String? = null,
    val nowPlayingSeriesId: String? = null,
    val nowPlayingTitle: String? = null,
    val nowPlayingEpisodeLabel: String? = null,
    val nowPlayingMediaType: String? = null,
    val nowPlayingPositionTicks: Long? = null,
) {
    val parsedState: SyncPlayGroupState
        get() = SyncPlayGroupState.fromWire(state)

    val hasProjectorParticipant: Boolean
        get() = participantDevices.any { it.isProjector }
}

@Serializable
data class SyncPlayGroupsResponse(
    val groups: List<SyncPlayOpenGroup> = emptyList(),
)

// ------------------------------------------------------------------ Exact Jellyfin SyncPlay wire DTOs

@Serializable
data class JfUtcTimeResponse(
    @SerialName("RequestReceptionTime") val requestReceptionTime: String = "",
    @SerialName("ResponseTransmissionTime") val responseTransmissionTime: String = "",
)

@Serializable
data class JfGroupInfoDto(
    @SerialName("GroupId") val groupId: String = "",
    @SerialName("GroupName") val groupName: String = "",
    @SerialName("State") val state: String = "Idle",
    @SerialName("Participants") val participants: List<String?> = emptyList(),
    @SerialName("LastUpdatedAt") val lastUpdatedAt: String = "",
) {
    fun cleanParticipants(): List<String> =
        participants.mapNotNull { it?.trim()?.takeIf { s -> s.isNotEmpty() } }

    fun toOpenGroup(): SyncPlayOpenGroup = SyncPlayOpenGroup(
        groupId = groupId.trim(),
        groupName = groupName.trim().ifBlank { "SyncPlay group" },
        state = state.ifBlank { "Idle" },
        participants = cleanParticipants(),
        lastUpdatedAt = lastUpdatedAt,
    )
}

@Serializable
data class JfNewGroupRequestDto(
    @SerialName("GroupName") val groupName: String,
)

@Serializable
data class JfJoinGroupRequestDto(
    @SerialName("GroupId") val groupId: String,
)

@Serializable
data class JfPlayRequestDto(
    @SerialName("PlayingQueue") val playingQueue: List<String>,
    @SerialName("PlayingItemPosition") val playingItemPosition: Int = 0,
    @SerialName("StartPositionTicks") val startPositionTicks: Long = 0L,
)

@Serializable
data class JfReadyRequestDto(
    @SerialName("When") val whenUtc: String,
    @SerialName("PositionTicks") val positionTicks: Long,
    @SerialName("IsPlaying") val isPlaying: Boolean,
    @SerialName("PlaylistItemId") val playlistItemId: String,
)

@Serializable
data class JfBufferRequestDto(
    @SerialName("When") val whenUtc: String,
    @SerialName("PositionTicks") val positionTicks: Long,
    @SerialName("IsPlaying") val isPlaying: Boolean,
    @SerialName("PlaylistItemId") val playlistItemId: String,
)

@Serializable
data class JfSeekRequestDto(
    @SerialName("PositionTicks") val positionTicks: Long,
)

@Serializable
data class JfPingRequestDto(
    @SerialName("Ping") val ping: Long,
)

@Serializable
data class JfQueueItem(
    @SerialName("ItemId") val itemId: String = "",
    @SerialName("PlaylistItemId") val playlistItemId: String = "",
)

@Serializable
data class JfPlayQueueUpdate(
    @SerialName("Reason") val reason: String = "",
    @SerialName("LastUpdate") val lastUpdate: String = "",
    @SerialName("Playlist") val playlist: List<JfQueueItem> = emptyList(),
    @SerialName("PlayingItemIndex") val playingItemIndex: Int = -1,
    @SerialName("StartPositionTicks") val startPositionTicks: Long = 0L,
    @SerialName("IsPlaying") val isPlaying: Boolean = false,
    @SerialName("ShuffleMode") val shuffleMode: String = "Sorted",
    @SerialName("RepeatMode") val repeatMode: String = "RepeatNone",
) {
    val currentItem: JfQueueItem?
        get() = playlist.getOrNull(playingItemIndex) ?: playlist.firstOrNull()
}

@Serializable
data class JfGroupStateUpdate(
    @SerialName("State") val state: String = "Idle",
    @SerialName("Reason") val reason: String = "",
)

@Serializable
data class JfSendCommand(
    @SerialName("GroupId") val groupId: String = "",
    @SerialName("PlaylistItemId") val playlistItemId: String = "",
    @SerialName("When") val whenUtc: String = "",
    @SerialName("PositionTicks") val positionTicks: Long? = null,
    @SerialName("Command") val command: String = "",
    @SerialName("EmittedAt") val emittedAt: String = "",
)

@Serializable
data class JfSessionPlayingRequest(
    @SerialName("ItemId") val itemId: String,
    @SerialName("MediaSourceId") val mediaSourceId: String,
    @SerialName("PositionTicks") val positionTicks: Long = 0L,
    @SerialName("IsPaused") val isPaused: Boolean = false,
    @SerialName("CanSeek") val canSeek: Boolean = true,
    @SerialName("PlayMethod") val playMethod: String = "DirectPlay",
    @SerialName("PlaySessionId") val playSessionId: String? = null,
)

// ------------------------------------------------------------------ WebSocket parsed messages

sealed interface SyncPlayWsMessage {
    data object KeepAlive : SyncPlayWsMessage
    data class ForceKeepAlive(val intervalSeconds: Int) : SyncPlayWsMessage
    data class Command(val command: JfSendCommand) : SyncPlayWsMessage
    data class GroupJoined(val groupId: String, val group: JfGroupInfoDto) : SyncPlayWsMessage
    data class GroupLeft(val groupId: String) : SyncPlayWsMessage
    data class UserJoined(val groupId: String, val username: String) : SyncPlayWsMessage
    data class UserLeft(val groupId: String, val username: String) : SyncPlayWsMessage
    data class StateUpdate(val groupId: String, val state: SyncPlayGroupState, val reason: String) : SyncPlayWsMessage
    data class PlayQueue(val groupId: String, val queue: JfPlayQueueUpdate) : SyncPlayWsMessage
    data class NotInGroup(val groupId: String) : SyncPlayWsMessage
    data class GroupDoesNotExist(val groupId: String) : SyncPlayWsMessage
    data class LibraryAccessDenied(val groupId: String) : SyncPlayWsMessage
}

object SyncPlayWireParser {
    val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        encodeDefaults = true
    }

    fun parseWebSocketMessage(rawText: String): SyncPlayWsMessage? {
        val root = runCatching { json.parseToJsonElement(rawText).jsonObject }.getOrNull() ?: return null
        val msgType = root["MessageType"]?.jsonPrimitive?.contentOrNull?.trim() ?: return null
        return when (msgType) {
            "KeepAlive" -> SyncPlayWsMessage.KeepAlive
            "ForceKeepAlive" -> {
                val sec = root["Data"]?.jsonPrimitive?.intOrNull ?: 60
                SyncPlayWsMessage.ForceKeepAlive(sec)
            }
            "SyncPlayCommand" -> {
                val dataEl = root["Data"] ?: return null
                val cmd = runCatching {
                    json.decodeFromJsonElement(JfSendCommand.serializer(), dataEl)
                }.getOrNull() ?: return null
                SyncPlayWsMessage.Command(cmd)
            }
            "SyncPlayGroupUpdate" -> parseGroupUpdate(root["Data"] as? JsonObject ?: return null)
            else -> null
        }
    }

    private fun parseGroupUpdate(dataObj: JsonObject): SyncPlayWsMessage? {
        val groupId = dataObj["GroupId"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val updateType = dataObj["Type"]?.jsonPrimitive?.contentOrNull?.trim() ?: return null
        val inner = dataObj["Data"]

        return when (updateType) {
            "GroupJoined" -> {
                val info = inner?.let {
                    runCatching { json.decodeFromJsonElement(JfGroupInfoDto.serializer(), it) }.getOrNull()
                } ?: return null
                SyncPlayWsMessage.GroupJoined(
                    groupId = groupId.ifBlank { info.groupId },
                    group = info,
                )
            }
            "GroupLeft" -> SyncPlayWsMessage.GroupLeft(groupId)
            "UserJoined" -> {
                val name = (inner as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (name.isEmpty()) null else SyncPlayWsMessage.UserJoined(groupId, name)
            }
            "UserLeft" -> {
                val name = (inner as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (name.isEmpty()) null else SyncPlayWsMessage.UserLeft(groupId, name)
            }
            "StateUpdate" -> {
                val su = inner?.let {
                    runCatching { json.decodeFromJsonElement(JfGroupStateUpdate.serializer(), it) }.getOrNull()
                } ?: return null
                SyncPlayWsMessage.StateUpdate(
                    groupId = groupId,
                    state = SyncPlayGroupState.fromWire(su.state),
                    reason = su.reason,
                )
            }
            "PlayQueue" -> {
                val pq = inner?.let {
                    runCatching { json.decodeFromJsonElement(JfPlayQueueUpdate.serializer(), it) }.getOrNull()
                } ?: return null
                SyncPlayWsMessage.PlayQueue(groupId = groupId, queue = pq)
            }
            "NotInGroup" -> SyncPlayWsMessage.NotInGroup(groupId)
            "GroupDoesNotExist" -> SyncPlayWsMessage.GroupDoesNotExist(groupId)
            "LibraryAccessDenied" -> SyncPlayWsMessage.LibraryAccessDenied(groupId)
            else -> null
        }
    }
}

// ------------------------------------------------------------------ Domain & UI state

enum class SyncPlayGroupState {
    IDLE,
    WAITING,
    PAUSED,
    PLAYING;

    companion object {
        fun fromWire(raw: String?): SyncPlayGroupState = when (raw?.trim()?.lowercase(Locale.US)) {
            "playing" -> PLAYING
            "paused" -> PAUSED
            "waiting" -> WAITING
            else -> IDLE
        }
    }
}

enum class SyncPlayConnectionStatus {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
}

enum class SyncPlayChipTone {
    OK,
    WARN,
    NEUTRAL,
    BAD,
}

data class SyncPlayStatusChip(
    val label: String,
    val tone: SyncPlayChipTone,
)

data class SyncPlayUiState(
    val joined: Boolean = false,
    val busy: Boolean = false,
    val connectionStatus: SyncPlayConnectionStatus = SyncPlayConnectionStatus.DISCONNECTED,
    val groupId: String? = null,
    val groupName: String? = null,
    val groupState: SyncPlayGroupState = SyncPlayGroupState.IDLE,
    val stateReason: String? = null,
    val participants: List<String> = emptyList(),
    val selfUserName: String = "ayush",
    val currentPlaylistItemId: String? = null,
    val currentQueueItemId: String? = null,
    val pingMs: Long? = null,
    val timeOffsetMs: Long? = null,
    val driftMs: Long = 0L,
    val driftSpeed: Float = 1.0f,
    val isLocalBuffering: Boolean = false,
    val openGroups: List<SyncPlayOpenGroup> = emptyList(),
    val loadingGroups: Boolean = false,
    val error: String? = null,
) {
    val otherParticipants: List<String>
        get() = participants.filterNot { it.equals(selfUserName, ignoreCase = true) }

    val statusChip: SyncPlayStatusChip?
        get() = SyncPlayHelpers.computeStatusChip(this)
}

/**
 * Commands emitted by [SyncPlayManager] to drive ExoPlayer deterministically.
 */
sealed interface SyncPlayPlayerCommand {
    data class SwitchItem(
        val jellyfinItemId: String,
        val startPositionMs: Long,
        val autoPlay: Boolean = false,
    ) : SyncPlayPlayerCommand

    data class ScheduleUnpause(
        val positionMs: Long,
        val delayMs: Long,
    ) : SyncPlayPlayerCommand

    data class PauseAt(
        val positionMs: Long?,
    ) : SyncPlayPlayerCommand

    data class SeekAndPause(
        val positionMs: Long,
    ) : SyncPlayPlayerCommand

    data class LocalCatchUpSeek(
        val positionMs: Long,
        val ensurePlaying: Boolean = false,
    ) : SyncPlayPlayerCommand

    data class SetDriftSpeed(
        val speed: Float,
    ) : SyncPlayPlayerCommand
}

object SyncPlayHelpers {
    fun formatDisplayName(raw: String): String {
        val clean = raw.trim()
        if (clean.isEmpty()) return "Someone"
        return clean.replaceFirstChar { ch ->
            if (ch.isLowerCase()) ch.titlecase(Locale.ENGLISH) else ch.toString()
        }
    }

    fun normalizeItemId(raw: String?): String =
        raw?.trim()?.replace("-", "")?.lowercase(Locale.US).orEmpty()

    fun computeStatusChip(state: SyncPlayUiState): SyncPlayStatusChip? {
        if (!state.joined) return null
        if (state.connectionStatus == SyncPlayConnectionStatus.RECONNECTING) {
            return SyncPlayStatusChip(label = "Reconnecting…", tone = SyncPlayChipTone.WARN)
        }
        if (state.connectionStatus == SyncPlayConnectionStatus.CONNECTING) {
            return SyncPlayStatusChip(label = "Connecting…", tone = SyncPlayChipTone.NEUTRAL)
        }
        if (state.isLocalBuffering) {
            return SyncPlayStatusChip(label = "Buffering…", tone = SyncPlayChipTone.WARN)
        }
        val others = state.otherParticipants
        val waitingTarget = when {
            others.size == 1 -> formatDisplayName(others.first())
            others.size > 1 -> "${others.size} others"
            else -> null
        }
        return when (state.groupState) {
            SyncPlayGroupState.WAITING -> {
                val lbl = if (waitingTarget != null) "Waiting for $waitingTarget" else "Syncing…"
                SyncPlayStatusChip(label = lbl, tone = SyncPlayChipTone.WARN)
            }
            SyncPlayGroupState.PAUSED -> {
                SyncPlayStatusChip(label = "Paused · ${state.participants.size.coerceAtLeast(1)}", tone = SyncPlayChipTone.NEUTRAL)
            }
            SyncPlayGroupState.PLAYING -> {
                val absDrift = kotlin.math.abs(state.driftMs)
                if (absDrift >= SyncPlayDriftController.SPEED_SYNC_ENTER_MS) {
                    SyncPlayStatusChip(label = "Syncing…", tone = SyncPlayChipTone.OK)
                } else if (others.size == 1) {
                    SyncPlayStatusChip(label = "Synced · ${formatDisplayName(others.first())}", tone = SyncPlayChipTone.OK)
                } else if (others.size > 1) {
                    SyncPlayStatusChip(label = "Synced · ${state.participants.size}", tone = SyncPlayChipTone.OK)
                } else {
                    SyncPlayStatusChip(label = "Synced", tone = SyncPlayChipTone.OK)
                }
            }
            SyncPlayGroupState.IDLE -> {
                val lbl = if (waitingTarget != null) "With $waitingTarget" else "Group ready"
                SyncPlayStatusChip(label = lbl, tone = SyncPlayChipTone.NEUTRAL)
            }
        }
    }

    /**
     * Matches open SyncPlay groups to a Watch/Seerr detail screen item (movie or TV show).
     */
    fun matchingGroupsForDetail(
        groups: List<SyncPlayOpenGroup>,
        item: SeerrItem?,
        episodes: List<WatchEpisode> = emptyList(),
        seriesJellyfinId: String? = null,
    ): List<SyncPlayOpenGroup> {
        if (groups.isEmpty() || item == null) return emptyList()
        val itemIds = buildSet {
            normalizeItemId(item.jellyfinItemId).takeIf { it.isNotEmpty() }?.let { add(it) }
            normalizeItemId(item.resumeJellyfinItemId).takeIf { it.isNotEmpty() }?.let { add(it) }
            episodes.forEach { ep ->
                normalizeItemId(ep.jellyfinItemId).takeIf { it.isNotEmpty() }?.let { add(it) }
            }
        }
        val seriesIds = buildSet {
            if (item.isTv) {
                normalizeItemId(item.jellyfinItemId).takeIf { it.isNotEmpty() }?.let { add(it) }
                normalizeItemId(seriesJellyfinId).takeIf { it.isNotEmpty() }?.let { add(it) }
            }
        }
        val normTitle = item.title.trim().lowercase(Locale.US)

        return groups.filter { g ->
            val npItem = normalizeItemId(g.nowPlayingItemId)
            val npSeries = normalizeItemId(g.nowPlayingSeriesId)
            val npTitle = g.nowPlayingTitle?.trim()?.lowercase(Locale.US).orEmpty()
            val gName = g.groupName.trim().lowercase(Locale.US)

            when {
                npItem.isNotEmpty() && npItem in itemIds -> true
                npSeries.isNotEmpty() && npSeries in seriesIds -> true
                normTitle.isNotEmpty() && npTitle.isNotEmpty() && npTitle == normTitle -> true
                normTitle.length >= 3 && gName.contains(normTitle) -> true
                else -> false
            }
        }
    }

    fun formatGroupSubtitle(group: SyncPlayOpenGroup, selfUserName: String = "ayush"): String {
        val parts = mutableListOf<String>()
        val people = group.participants.map { p ->
            if (p.equals(selfUserName, ignoreCase = true)) "${formatDisplayName(p)} (you)" else formatDisplayName(p)
        }
        if (people.isNotEmpty()) {
            parts.add(people.joinToString(", "))
        }
        val watching = buildList {
            group.nowPlayingTitle?.takeIf { it.isNotBlank() }?.let { add(it) }
            group.nowPlayingEpisodeLabel?.takeIf { it.isNotBlank() }?.let { add(it) }
        }.joinToString(" · ")
        if (watching.isNotBlank()) {
            parts.add(watching)
        }
        return parts.joinToString(" · ").ifBlank { group.state }
    }

    fun formatParticipantWithDevice(
        participant: String,
        devices: List<SyncPlayParticipantDevice>,
    ): String {
        val display = formatDisplayName(participant)
        val matching = devices.filter { it.userName.equals(participant, ignoreCase = true) }
        val projector = matching.firstOrNull { it.isProjector }
        if (projector != null) {
            return "$display · Projector"
        }
        return display
    }

    fun formatVoicePresenceLabel(peers: List<VoicePeerInfo>): String? {
        if (peers.isEmpty()) return null
        val names = peers
            .map { formatDisplayName(it.userName.ifBlank { it.deviceName }) }
            .distinct()
        return when (names.size) {
            0 -> null
            1 -> "${names.first()} in voice"
            2 -> "${names[0]} & ${names[1]} in voice"
            else -> "${names[0]} + ${names.size - 1} in voice"
        }
    }

    fun deriveVoiceSignalingUrl(
        jellyfinUrl: String,
        explicitVoiceUrl: String? = null,
    ): String {
        val explicit = explicitVoiceUrl?.trim().orEmpty()
        if (explicit.isNotEmpty()) return explicit
        val clean = jellyfinUrl.trim().trimEnd('/')
        if (clean.isEmpty()) return ""
        val uri = runCatching { java.net.URI(clean) }.getOrNull() ?: return ""
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return ""
        val scheme = if (uri.scheme.equals("https", ignoreCase = true)) "wss" else "ws"
        val hostPart = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
        return "$scheme://$hostPart:8925/api/voice/ws"
    }

    /**
     * Matches an active TV/Projector session to an open SyncPlay room so the TV Remote
     * and Now Playing bar can surface room state and a quick voice toggle.
     */
    fun findGroupForTvSession(
        groups: List<SyncPlayOpenGroup>,
        sessionId: String? = null,
        nowPlayingItemId: String? = null,
        nowPlayingSeriesId: String? = null,
        deviceName: String? = null,
    ): SyncPlayOpenGroup? {
        if (groups.isEmpty()) return null
        val cleanSid = sessionId?.trim().orEmpty()
        if (cleanSid.isNotEmpty()) {
            groups.firstOrNull { g ->
                g.participantDevices.any { it.sessionId.equals(cleanSid, ignoreCase = true) }
            }?.let { return it }
        }
        val normItem = normalizeItemId(nowPlayingItemId)
        val normSeries = normalizeItemId(nowPlayingSeriesId)
        val devLower = deviceName?.trim()?.lowercase(Locale.US).orEmpty()
        val isProjectorDev = devLower.contains("lumio") || devLower.contains("projector")

        if (isProjectorDev) {
            groups.firstOrNull { it.includesCurrentUser && it.hasProjectorParticipant }?.let { return it }
        }
        if (normItem.isNotEmpty()) {
            groups.firstOrNull { g ->
                g.includesCurrentUser && normalizeItemId(g.nowPlayingItemId) == normItem
            }?.let { return it }
        }
        if (normSeries.isNotEmpty()) {
            groups.firstOrNull { g ->
                g.includesCurrentUser && normalizeItemId(g.nowPlayingSeriesId) == normSeries
            }?.let { return it }
        }
        if (isProjectorDev) {
            groups.firstOrNull { it.includesCurrentUser }?.let { return it }
        }
        return null
    }
}
