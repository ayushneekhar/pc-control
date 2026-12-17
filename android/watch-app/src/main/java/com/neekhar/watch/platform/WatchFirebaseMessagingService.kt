package com.neekhar.watch.platform

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.neekhar.pccontrol.feature.tvremote.TvMediaControlController

/**
 * FCM entry point for the standalone Watch app (`com.neekhar.watch`).
 *
 * Registers refreshed tokens with `app = "watch"` and routes incoming `tv_session`, `watch`,
 * `syncplay`, `media`, `downloads`, and media-category `notify` pushes cleanly into
 * `WatchMainActivity` via `neekharwatch://...` deep links.
 */
class WatchFirebaseMessagingService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        WatchPushManager.registerTokenBlocking(applicationContext, token)
        try {
            WatchPushManager.onTokenRefreshed?.invoke(token)
        } catch (_: Exception) {
        }
    }

    override fun onMessageReceived(msg: RemoteMessage) {
        val d = msg.data
        val kind = d["kind"]?.trim()?.lowercase().orEmpty()
        if (kind == "tv_session") {
            TvMediaControlController.onFcmTransition(this, d)
            return
        }

        val id = d["id"]?.takeIf { it.isNotBlank() }
            ?: d["group_id"]?.takeIf { it.isNotBlank() }
            ?: d["item_id"]?.takeIf { it.isNotBlank() }
            ?: return
        val title = d["title"].orEmpty()
        val body = d["body"].orEmpty()
        val category = d["cat"]?.takeIf { it.isNotBlank() }
        val imagePath = d["image"]?.takeIf { it.isNotBlank() }
        val link = d["link"]?.takeIf { it.isNotBlank() }
        val groupId = (d["group_id"] ?: d["groupId"])?.takeIf { it.isNotBlank() }
        val itemId = (d["item_id"] ?: d["itemId"])?.takeIf { it.isNotBlank() }
        val tmdbId = (d["tmdb_id"] ?: d["tmdbId"])?.toIntOrNull()
        val mediaType = (d["media_type"] ?: d["mediaType"])?.takeIf { it.isNotBlank() }

        when (kind) {
            "notify",
            "watch",
            "syncplay",
            "media",
            "media_ready",
            "jellyfin",
            "downloads",
            "tv_remote",
            -> {
                if (title.isBlank() && body.isBlank()) return
                WatchNotifier.showNotification(
                    ctx = this,
                    id = id,
                    title = title.ifBlank { "Watch" },
                    body = body,
                    kind = kind,
                    category = category,
                    imagePath = imagePath,
                    link = link,
                    groupId = groupId,
                    itemId = itemId,
                    tmdbId = tmdbId,
                    mediaType = mediaType,
                )
            }
        }
    }
}
