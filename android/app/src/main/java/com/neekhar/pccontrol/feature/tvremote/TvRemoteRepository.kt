package com.neekhar.pccontrol.feature.tvremote

import com.neekhar.pccontrol.core.network.ApiResult
import com.neekhar.pccontrol.core.network.PcApiClient
import com.neekhar.pccontrol.core.network.SseMessage
import com.neekhar.pccontrol.feature.seerr.PlayOnTvRequestBody
import com.neekhar.pccontrol.feature.seerr.PlayOnTvResponse
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.serialization.Serializable
import java.net.URLEncoder

sealed interface TvStreamMessage {
    data object Connected : TvStreamMessage
    data class SessionUpdate(val event: TvStreamEvent) : TvStreamMessage
    data class ProjectorRemoteUpdate(val status: ProjectorRemoteStatusResponse) : TvStreamMessage
    data class ServerError(val message: String) : TvStreamMessage
    data class Reconnecting(val attempt: Int, val error: String?) : TvStreamMessage
}

@Serializable
private data class TvStreamErrorPayload(
    val error: String = "",
)

class TvRemoteRepository(
    private val api: PcApiClient,
) {
    fun evictIdleConnections() {
        api.evictIdleConnections()
    }

    suspend fun getDevices(): ApiResult<TvDevicesResponse> {
        return api.getJson<TvDevicesResponse>(
            pathOrUrl = "/pc/api/jellyfin/tv/devices",
            timeoutMs = 8_000L,
        )
    }

    suspend fun getSession(
        sessionId: String? = null,
        deviceName: String? = null,
        fastTailscaleFailover: Boolean = false,
        timeoutMs: Long = 8_000L,
    ): ApiResult<TvSessionResponse> {
        val suffix = buildSessionQuerySuffix(sessionId, deviceName)
        return api.getJson<TvSessionResponse>(
            pathOrUrl = "/pc/api/jellyfin/tv/session$suffix",
            timeoutMs = timeoutMs,
            firstTailscaleTimeoutMs = if (fastTailscaleFailover) FAST_TAILSCALE_TIMEOUT_MS else null,
            retryOnTransportError = true,
        )
    }

    fun streamSession(
        sessionId: String? = null,
        deviceName: String? = null,
    ): Flow<TvStreamMessage> {
        val suffix = buildSessionQuerySuffix(sessionId, deviceName)
        return api.sseStatusFlow(
            url = "/pc/api/jellyfin/tv/stream$suffix",
            initialRetryMs = 1_500L,
            maxRetryMs = 20_000L,
        ).mapNotNull { msg ->
            when (msg) {
                is SseMessage.Connected -> TvStreamMessage.Connected
                is SseMessage.Reconnecting -> TvStreamMessage.Reconnecting(
                    attempt = msg.attempt,
                    error = msg.error,
                )
                is SseMessage.Event -> {
                    when (msg.event.event) {
                        "session" -> runCatching {
                            api.json.decodeFromString<TvStreamEvent>(msg.event.data)
                        }.getOrNull()?.let { TvStreamMessage.SessionUpdate(it) }

                        "projector_remote" -> runCatching {
                            api.json.decodeFromString<ProjectorRemoteStatusResponse>(msg.event.data)
                        }.getOrNull()?.let { TvStreamMessage.ProjectorRemoteUpdate(it) }

                        "error" -> {
                            val err = runCatching {
                                api.json.decodeFromString<TvStreamErrorPayload>(msg.event.data).error
                            }.getOrNull()?.takeIf { it.isNotBlank() }
                                ?: "TV session stream error"
                            TvStreamMessage.ServerError(err)
                        }

                        else -> null
                    }
                }
            }
        }
    }

    suspend fun sendCommand(
        request: TvCommandRequest,
        fastTailscaleFailover: Boolean = false,
        retryOnTransportError: Boolean = true,
        timeoutMs: Long = 10_000L,
    ): ApiResult<TvCommandResponse> {
        return api.postJson<TvCommandRequest, TvCommandResponse>(
            pathOrUrl = "/pc/api/jellyfin/tv/command",
            body = request,
            timeoutMs = timeoutMs,
            firstTailscaleTimeoutMs = if (fastTailscaleFailover) FAST_TAILSCALE_TIMEOUT_MS else null,
            retryOnTransportError = retryOnTransportError,
        )
    }

    suspend fun setSubtitleOffset(request: TvSubtitleOffsetRequest): ApiResult<TvSubtitleOffsetResponse> {
        return api.postJson<TvSubtitleOffsetRequest, TvSubtitleOffsetResponse>(
            pathOrUrl = "/pc/api/jellyfin/tv/subtitle-offset",
            body = request,
            timeoutMs = 20_000L,
        )
    }

    suspend fun getProjectorPower(refresh: Boolean = false): ApiResult<ProjectorPowerResponse> {
        val suffix = if (refresh) "?refresh=1" else ""
        return api.getJson<ProjectorPowerResponse>(
            pathOrUrl = "/pc/api/tv/projector/power$suffix",
            timeoutMs = 8_000L,
        )
    }

    suspend fun setProjectorPower(action: String): ApiResult<ProjectorPowerResponse> {
        return api.postJson<ProjectorPowerRequest, ProjectorPowerResponse>(
            pathOrUrl = "/pc/api/tv/projector/power",
            body = ProjectorPowerRequest(action = action),
            timeoutMs = 20_000L,
        )
    }

    suspend fun getProjectorRemoteStatus(): ApiResult<ProjectorRemoteStatusResponse> {
        return api.getJson<ProjectorRemoteStatusResponse>(
            pathOrUrl = "/pc/api/projector/remote/status",
            timeoutMs = 6_000L,
            firstTailscaleTimeoutMs = FAST_TAILSCALE_TIMEOUT_MS,
            retryOnTransportError = true,
        )
    }

    suspend fun startProjectorRemotePairing(): ApiResult<ProjectorRemotePairStartResponse> {
        return api.postJson<ProjectorRemotePairStartResponse>(
            pathOrUrl = "/pc/api/projector/remote/pair/start",
            bodyJson = "{}",
            timeoutMs = 15_000L,
        )
    }

    suspend fun finishProjectorRemotePairing(code: String): ApiResult<ProjectorRemoteStatusResponse> {
        return api.postJson<ProjectorRemotePairFinishRequest, ProjectorRemoteStatusResponse>(
            pathOrUrl = "/pc/api/projector/remote/pair/finish",
            body = ProjectorRemotePairFinishRequest(code = code),
            timeoutMs = 18_000L,
        )
    }

    suspend fun unpairProjectorRemote(): ApiResult<ProjectorRemoteStatusResponse> {
        return api.postJson<ProjectorRemoteStatusResponse>(
            pathOrUrl = "/pc/api/projector/remote/unpair",
            bodyJson = "{}",
            timeoutMs = 10_000L,
        )
    }

    suspend fun sendProjectorRemoteKey(
        key: String,
        direction: String = "SHORT",
    ): ApiResult<ProjectorRemoteKeyResponse> {
        return api.postJson<ProjectorRemoteKeyRequest, ProjectorRemoteKeyResponse>(
            pathOrUrl = "/pc/api/projector/remote/key",
            body = ProjectorRemoteKeyRequest(key = key, direction = direction),
            timeoutMs = 5_000L,
            firstTailscaleTimeoutMs = FAST_TAILSCALE_TIMEOUT_MS,
            retryOnTransportError = false,
        )
    }

    suspend fun sendProjectorRemoteText(text: String): ApiResult<ProjectorRemoteTextResponse> {
        return api.postJson<ProjectorRemoteTextRequest, ProjectorRemoteTextResponse>(
            pathOrUrl = "/pc/api/projector/remote/text",
            body = ProjectorRemoteTextRequest(text = text),
            timeoutMs = 8_000L,
            firstTailscaleTimeoutMs = FAST_TAILSCALE_TIMEOUT_MS,
        )
    }

    suspend fun launchProjectorRemoteApp(app: String): ApiResult<ProjectorRemoteLaunchResponse> {
        return api.postJson<ProjectorRemoteLaunchRequest, ProjectorRemoteLaunchResponse>(
            pathOrUrl = "/pc/api/projector/remote/launch",
            body = ProjectorRemoteLaunchRequest(app = app),
            timeoutMs = 10_000L,
        )
    }

    suspend fun playOnTv(
        mediaUrl: String? = null,
        tmdbId: Int? = null,
        mediaType: String = "movie",
        title: String? = null,
        jellyfinItemId: String? = null,
        startPositionTicks: Long? = null,
        sessionId: String? = null,
        deviceName: String? = null,
    ): ApiResult<PlayOnTvResponse> {
        val type = when (mediaType.trim().lowercase()) {
            "episode" -> "episode"
            "tv" -> "tv"
            else -> "movie"
        }
        val isProjectorWake = sessionId == PROJECTOR_WAKE_SESSION_ID
        return api.postJson<PlayOnTvRequestBody, PlayOnTvResponse>(
            pathOrUrl = "/pc/api/jellyfin/play-on-tv",
            body = PlayOnTvRequestBody(
                mediaUrl = mediaUrl?.takeIf { it.isNotBlank() },
                tmdbId = tmdbId?.takeIf { it > 0 },
                mediaType = type,
                title = title?.takeIf { it.isNotBlank() },
                jellyfinItemId = jellyfinItemId?.takeIf { it.isNotBlank() },
                startPositionTicks = startPositionTicks?.takeIf { it > 0L },
                sessionId = if (isProjectorWake) null else sessionId?.takeIf { it.isNotBlank() },
                deviceName = deviceName?.takeIf { it.isNotBlank() },
                autoWake = if (isProjectorWake) true else null,
            ),
            timeoutMs = if (isProjectorWake) 35_000L else 12_000L,
        )
    }

    fun resolveImageUrl(pathOrUrl: String?): String? {
        val trimmed = pathOrUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return api.resolveUrl(trimmed)
    }

    fun resolveTailscaleUrl(pathOrUrl: String?): String {
        val raw = pathOrUrl?.trim().orEmpty()
        if (raw.isEmpty()) return ""
        if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
            return raw
        }
        val base = api.tailscaleBaseUrl.trimEnd('/')
        val norm = if (raw.startsWith("/")) raw else "/$raw"
        return "$base$norm"
    }

    private fun buildSessionQuerySuffix(
        sessionId: String?,
        deviceName: String?,
    ): String {
        val params = buildList {
            sessionId?.trim()?.takeIf { it.isNotEmpty() }?.let {
                add("sessionId=${URLEncoder.encode(it, "UTF-8")}")
            }
            deviceName?.trim()?.takeIf { it.isNotEmpty() }?.let {
                add("deviceName=${URLEncoder.encode(it, "UTF-8")}")
            }
        }
        return if (params.isNotEmpty()) "?${params.joinToString("&")}" else ""
    }

    companion object {
        const val FAST_TAILSCALE_TIMEOUT_MS: Long = 2_500L
    }
}
