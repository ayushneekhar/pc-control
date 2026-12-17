package com.neekhar.watch.navigation

import com.neekhar.watch.WatchAppConfig
import kotlinx.serialization.Serializable
import java.net.URI
import java.net.URLDecoder

/**
 * Type-safe Navigation Compose routes for the standalone Watch application.
 */
@Serializable
sealed interface WatchRoute {
    @Serializable
    data object Watch : WatchRoute

    @Serializable
    data object Downloads : WatchRoute

    @Serializable
    data object Remote : WatchRoute

    @Serializable
    data object Account : WatchRoute

    @Serializable
    data class SeerrDetail(
        val mediaType: String,
        val id: Int,
    ) : WatchRoute

    @Serializable
    data class SeerrPerson(val id: Int) : WatchRoute

    @Serializable
    data class WatchPlayer(
        val jellyfinItemId: String? = null,
        val tmdbId: Int? = null,
        val mediaType: String? = null,
        val season: Int? = null,
        val episode: Int? = null,
        val preferOffline: Boolean = false,
        val syncPlayGroupId: String? = null,
        val mediaSourceId: String? = null,
    ) : WatchRoute

    @Serializable
    data object ConnectionSettings : WatchRoute
}

/**
 * Parsed target for an incoming `neekharwatch://...` (or invite) deep link.
 */
sealed interface WatchDeepLinkTarget {
    data class Route(val route: WatchRoute) : WatchDeepLinkTarget
    data class Invite(val rawInput: String) : WatchDeepLinkTarget
}

/**
 * Pure JVM deep-link parser for the standalone Watch app (`neekharwatch://...`).
 */
object WatchDeepLinkParser {

    fun parseUri(rawUri: String?): WatchDeepLinkTarget? {
        val trimmed = rawUri?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null

        return when (scheme) {
            WatchAppConfig.DEEP_LINK_SCHEME -> parseWatchScheme(uri, trimmed)
            "https", "http" -> parseHttpInviteUri(uri, trimmed)
            else -> null
        }
    }

    private fun parseWatchScheme(uri: URI, raw: String): WatchDeepLinkTarget? {
        val host = uri.host?.takeIf { it.isNotBlank() }
        val extraSegments = pathSegments(uri.rawPath)
        val segments = buildList {
            if (host != null) add(host)
            addAll(extraSegments)
        }.map { decodeSegment(it) }.filter { it.isNotEmpty() }

        if (segments.isEmpty()) return WatchDeepLinkTarget.Route(WatchRoute.Watch)

        val query = parseQueryParams(uri.rawQuery)
        val first = segments[0].lowercase()

        if (first == "invite") {
            // Normalize `neekharwatch://invite...` to `pccontrol://invite...` so `:core`'s InviteParser accepts it directly.
            val normalized = raw.replaceFirst(
                Regex("^${WatchAppConfig.DEEP_LINK_SCHEME}://", RegexOption.IGNORE_CASE),
                "pccontrol://",
            )
            return WatchDeepLinkTarget.Invite(normalized)
        }

        val route: WatchRoute = when (first) {
            "watch", "seerr", "home", "media" -> parseWatchOrMediaRoute(segments, query)
            "person" -> {
                val id = segments.getOrNull(1)?.toIntOrNull() ?: query["id"]?.toIntOrNull()
                if (id != null && id > 0) WatchRoute.SeerrPerson(id = id) else WatchRoute.Watch
            }
            "downloads", "offline" -> WatchRoute.Downloads
            "remote", "tv-remote", "tv" -> WatchRoute.Remote
            "account", "settings" -> WatchRoute.Account
            "connection", "connection-settings", "server" -> WatchRoute.ConnectionSettings
            "play", "player" -> {
                val itemId = segments.getOrNull(1)?.takeIf { it.isNotBlank() }
                    ?: (query["itemId"] ?: query["jellyfinItemId"] ?: query["item_id"])?.takeIf { it.isNotBlank() }
                val tmdbId = (query["tmdbId"] ?: query["tmdb_id"])?.toIntOrNull()?.takeIf { it > 0 }
                val mediaType = (query["mediaType"] ?: query["media_type"])?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                val season = query["season"]?.toIntOrNull()
                val episode = query["episode"]?.toIntOrNull()
                val preferOffline = query["offline"] in setOf("1", "true", "yes") ||
                    query["preferOffline"] in setOf("1", "true", "yes")
                val groupId = (query["groupId"] ?: query["syncPlayGroupId"] ?: query["group_id"])?.takeIf { it.isNotBlank() }
                val mediaSourceId = (query["mediaSourceId"] ?: query["media_source_id"])?.takeIf { it.isNotBlank() }
                if (itemId != null || tmdbId != null || groupId != null) {
                    WatchRoute.WatchPlayer(
                        jellyfinItemId = itemId,
                        tmdbId = tmdbId,
                        mediaType = mediaType,
                        season = season,
                        episode = episode,
                        preferOffline = preferOffline,
                        syncPlayGroupId = groupId,
                        mediaSourceId = mediaSourceId,
                    )
                } else {
                    WatchRoute.Watch
                }
            }
            "syncplay" -> {
                val groupId = segments.getOrNull(1)?.takeIf { it.isNotBlank() }
                    ?: (query["groupId"] ?: query["group_id"])?.takeIf { it.isNotBlank() }
                val itemId = (query["itemId"] ?: query["jellyfinItemId"] ?: query["item_id"])?.takeIf { it.isNotBlank() }
                val mediaType = (query["mediaType"] ?: query["media_type"])?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                if (groupId != null) {
                    WatchRoute.WatchPlayer(
                        jellyfinItemId = itemId,
                        mediaType = mediaType,
                        syncPlayGroupId = groupId,
                    )
                } else {
                    WatchRoute.Watch
                }
            }
            else -> return null
        }
        return WatchDeepLinkTarget.Route(route)
    }

    private fun parseWatchOrMediaRoute(
        segments: List<String>,
        query: Map<String, String>,
    ): WatchRoute {
        if (segments.size >= 3 && segments[1].equals("person", ignoreCase = true)) {
            val id = segments[2].toIntOrNull()
            if (id != null && id > 0) return WatchRoute.SeerrPerson(id = id)
        }
        if (segments.size >= 3) {
            val mediaType = segments[1].lowercase()
            val id = segments[2].toIntOrNull()
            if (id != null && id > 0 && mediaType in setOf("movie", "tv", "collection")) {
                return WatchRoute.SeerrDetail(mediaType = mediaType, id = id)
            }
        }
        val queryGroup = (query["groupId"] ?: query["syncPlayGroupId"])?.takeIf { it.isNotBlank() }
        if (queryGroup != null) {
            return WatchRoute.WatchPlayer(
                jellyfinItemId = query["itemId"]?.takeIf { it.isNotBlank() },
                syncPlayGroupId = queryGroup,
            )
        }
        return WatchRoute.Watch
    }

    private fun parseHttpInviteUri(uri: URI, raw: String): WatchDeepLinkTarget? {
        val segments = pathSegments(uri.rawPath)
        val inviteIdx = segments.indexOfFirst { it.equals("invite", ignoreCase = true) }
        if (inviteIdx >= 0 && inviteIdx + 1 < segments.size &&
            (inviteIdx == 0 || (inviteIdx == 1 && segments[0].equals("pc", ignoreCase = true)))
        ) {
            return WatchDeepLinkTarget.Invite(raw)
        }
        return null
    }

    private fun pathSegments(rawPath: String?): List<String> =
        rawPath?.split("/")?.filter { it.isNotEmpty() } ?: emptyList()

    private fun decodeSegment(segment: String): String =
        runCatching { URLDecoder.decode(segment, "UTF-8") }.getOrDefault(segment)

    private fun parseQueryParams(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        val map = mutableMapOf<String, String>()
        rawQuery.split("&").forEach { part ->
            if (part.isEmpty()) return@forEach
            val idx = part.indexOf('=')
            if (idx > 0) {
                val k = decodeSegment(part.substring(0, idx))
                val v = decodeSegment(part.substring(idx + 1))
                map[k] = v
            }
        }
        return map
    }
}
