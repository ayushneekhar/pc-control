package com.neekhar.watch.platform

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.neekhar.pccontrol.core.platform.PlatformHttp
import com.neekhar.pccontrol.core.platform.PlatformPrefs
import com.neekhar.pccontrol.feature.tvremote.TvMediaControlController
import com.neekhar.pccontrol.feature.watch.downloads.WatchDownloadService
import com.neekhar.pccontrol.feature.watch.voice.VoiceChatService
import com.neekhar.watch.R
import com.neekhar.watch.WatchAppConfig
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Pure-JVM notification link & channel resolver for standalone Watch FCM pushes.
 * Rewrites compatible `pccontrol://` Watch links into `neekharwatch://` and ensures external links
 * stay scoped to the user's configured Tailscale or Public API hosts.
 */
object WatchNotificationRouter {
    const val CH_AVAILABLE = "watch_available"
    const val CH_GRABBED = "watch_grabbed"
    const val CH_PROBLEMS = "watch_problems"
    const val CH_SYNCPLAY = "watch_syncplay"
    const val CH_MEDIA = "watch_media"
    const val CH_DOWNLOADS = "watch_downloads"
    const val CH_MESSAGES = "watch_messages"

    fun resolveChannelId(kind: String?, category: String?): String {
        val cat = category?.trim()?.lowercase().orEmpty()
        val k = kind?.trim()?.lowercase().orEmpty()
        return when {
            cat == "available" || k == "media_ready" -> CH_AVAILABLE
            cat == "grabbed" -> CH_GRABBED
            cat == "problems" -> CH_PROBLEMS
            cat == "syncplay" || k == "syncplay" -> CH_SYNCPLAY
            cat in setOf("downloads", "qwen_done", "live") || k == "downloads" -> CH_DOWNLOADS
            cat in setOf("media", "jellyfin", "watch") || k in setOf("media", "jellyfin", "watch", "tv_remote") -> CH_MEDIA
            else -> CH_MESSAGES
        }
    }

    /**
     * Resolves a safe tap URI (`neekharwatch://...`, or an explicitly allowed server `https://...` URL)
     * for an incoming Watch FCM payload.
     */
    fun resolveTapUri(
        kind: String?,
        category: String?,
        link: String? = null,
        groupId: String? = null,
        itemId: String? = null,
        tmdbId: Int? = null,
        mediaType: String? = null,
        allowedHosts: Set<String> = emptySet(),
    ): String {
        val cleanLink = link?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanLink != null) {
            normalizeLink(cleanLink, allowedHosts)?.let { return it }
        }

        val cleanGroup = groupId?.trim()?.takeIf { it.isNotEmpty() }
        val cleanItem = itemId?.trim()?.takeIf { it.isNotEmpty() }
        val cleanType = mediaType?.trim()?.lowercase()?.takeIf { it in setOf("movie", "tv", "collection") }
        val k = kind?.trim()?.lowercase().orEmpty()
        val cat = category?.trim()?.lowercase().orEmpty()

        return when {
            cleanGroup != null -> {
                val base = "${WatchAppConfig.DEEP_LINK_SCHEME}://syncplay/${encode(cleanGroup)}"
                if (cleanItem != null) "$base?itemId=${encode(cleanItem)}" else base
            }
            tmdbId != null && tmdbId > 0 && cleanType != null -> {
                "${WatchAppConfig.DEEP_LINK_SCHEME}://watch/$cleanType/$tmdbId"
            }
            cleanItem != null && (k == "watch" || k == "media" || k == "media_ready" || cat == "watch") -> {
                "${WatchAppConfig.DEEP_LINK_SCHEME}://play?itemId=${encode(cleanItem)}"
            }
            k == "tv_remote" || cat == "tv_remote" -> "${WatchAppConfig.DEEP_LINK_SCHEME}://remote"
            k == "downloads" || cat in setOf("downloads", "grabbed", "problems", "qwen_done", "live") ->
                "${WatchAppConfig.DEEP_LINK_SCHEME}://downloads"
            else -> "${WatchAppConfig.DEEP_LINK_SCHEME}://watch"
        }
    }

    internal fun normalizeLink(rawLink: String, allowedHosts: Set<String>): String? {
        val uri = runCatching { URI(rawLink) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        return when (scheme) {
            WatchAppConfig.DEEP_LINK_SCHEME -> rawLink
            "pccontrol" -> rewritePcControlLink(uri)
            "https", "http" -> {
                val host = uri.host?.lowercase() ?: return null
                if (host in allowedHosts) rawLink else null
            }
            else -> null
        }
    }

    private fun rewritePcControlLink(uri: URI): String {
        val host = uri.host?.lowercase().orEmpty()
        val path = uri.rawPath.orEmpty()
        val query = uri.rawQuery?.takeIf { it.isNotBlank() }?.let { "?$it" }.orEmpty()
        val mappedTarget = when (host) {
            "seerr", "watch" -> "watch$path$query"
            "tv-remote", "tv", "remote" -> "remote$query"
            "downloads" -> "downloads$query"
            "invite" -> "invite$path$query"
            else -> "watch"
        }
        return "${WatchAppConfig.DEEP_LINK_SCHEME}://$mappedTarget"
    }

    private fun encode(raw: String): String =
        runCatching { URLEncoder.encode(raw, "UTF-8") }.getOrDefault(raw)
}

/**
 * Notification channels and Watch-focused FCM notification presenter.
 */
object WatchNotifier {
    private const val ID_NOTIFICATION = 104
    private val IMAGE_PATH_RE = Regex("^/pc/api/notify/image/[0-9a-f]{16}$")

    fun ensureChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        val channels = listOf(
            NotificationChannel(
                WatchNotificationRouter.CH_AVAILABLE,
                "Available to watch",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "Movies and episodes ready to stream"
            },
            NotificationChannel(
                WatchNotificationRouter.CH_GRABBED,
                "Media grabbed",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Requested titles grabbed by Radarr or Sonarr"
            },
            NotificationChannel(
                WatchNotificationRouter.CH_PROBLEMS,
                "Media problems",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "Failed or stalled media downloads"
            },
            NotificationChannel(
                WatchNotificationRouter.CH_SYNCPLAY,
                "Watch together",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "SyncPlay room invites and group activity"
            },
            NotificationChannel(
                WatchNotificationRouter.CH_MEDIA,
                "Media & TV",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "Jellyfin and Watch activity updates"
            },
            NotificationChannel(
                WatchNotificationRouter.CH_DOWNLOADS,
                "Downloads",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "Media download updates"
            },
            NotificationChannel(
                WatchNotificationRouter.CH_MESSAGES,
                "Watch alerts",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "General Watch notifications and test pushes"
            },
        )
        channels.forEach { nm.createNotificationChannel(it) }
        WatchDownloadService.ensureChannel(ctx)
        TvMediaControlController.ensureChannel(ctx)
        VoiceChatService.ensureChannel(ctx)
    }

    fun showNotification(
        ctx: Context,
        id: String,
        title: String,
        body: String,
        kind: String? = null,
        category: String? = null,
        imagePath: String? = null,
        link: String? = null,
        groupId: String? = null,
        itemId: String? = null,
        tmdbId: Int? = null,
        mediaType: String? = null,
    ) {
        ensureChannels(ctx)
        val channelId = WatchNotificationRouter.resolveChannelId(kind, category)
        val allowedHosts = buildSet {
            runCatching { URI(PlatformPrefs.serverUrl(ctx)).host?.lowercase() }.getOrNull()?.let { add(it) }
            runCatching { URI(PlatformPrefs.apiUrl(ctx)).host?.lowercase() }.getOrNull()?.let { add(it) }
        }
        val tapUri = WatchNotificationRouter.resolveTapUri(
            kind = kind,
            category = category,
            link = link,
            groupId = groupId,
            itemId = itemId,
            tmdbId = tmdbId,
            mediaType = mediaType,
            allowedHosts = allowedHosts,
        )

        val tapIntent = Intent(Intent.ACTION_VIEW, Uri.parse(tapUri)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (tapUri.startsWith("${WatchAppConfig.DEEP_LINK_SCHEME}://", ignoreCase = true)) {
                setPackage(ctx.packageName)
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
        }
        val contentPendingIntent = PendingIntent.getActivity(
            ctx,
            id.hashCode(),
            tapIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val builder = NotificationCompat.Builder(ctx, channelId)
            .setSmallIcon(R.drawable.ic_stat_watch)
            .setContentTitle(title.ifBlank { "Watch" })
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setPriority(
                if (channelId == WatchNotificationRouter.CH_SYNCPLAY || channelId == WatchNotificationRouter.CH_PROBLEMS) {
                    NotificationCompat.PRIORITY_HIGH
                } else {
                    NotificationCompat.PRIORITY_DEFAULT
                },
            )
            .setContentIntent(contentPendingIntent)

        if (!imagePath.isNullOrBlank()) {
            fetchImage(ctx, imagePath)?.let { bmp ->
                builder.setLargeIcon(bmp)
                builder.setStyle(
                    NotificationCompat.BigPictureStyle()
                        .bigPicture(bmp)
                        .bigLargeIcon(null as Bitmap?),
                )
            }
        }

        try {
            NotificationManagerCompat.from(ctx).notify(id, ID_NOTIFICATION, builder.build())
        } catch (_: SecurityException) {
        }
    }

    private fun fetchImage(ctx: Context, path: String): Bitmap? {
        if (!IMAGE_PATH_RE.matches(path)) return null
        return try {
            val client = PlatformHttp.defaultClient.newBuilder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .build()
            val req = PlatformHttp.apiRequestBuilder(ctx, path).get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val bytes = resp.body?.bytes() ?: return null
                if (bytes.size > 5 * 1024 * 1024) return null
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }
        } catch (_: Exception) {
            null
        }
    }
}
