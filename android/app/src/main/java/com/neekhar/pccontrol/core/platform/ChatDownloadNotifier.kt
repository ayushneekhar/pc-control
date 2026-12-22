package com.neekhar.pccontrol.core.platform

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import java.util.Locale

/**
 * Posts progress, completion, and failure notifications for chat video & file downloads
 * on [PcNotifier.CH_DOWNLOADS] (`IMPORTANCE_LOW` so chunk updates never buzz repeatedly).
 */
object ChatDownloadNotifier {
    private const val ID_CHAT_DOWNLOAD = 45
    private const val TAG_PREFIX = "chat_dl_"

    fun showProgress(
        ctx: Context,
        attachmentId: String,
        fileName: String,
        bytesDownloaded: Long,
        totalBytes: Long,
        savingToDevice: Boolean = false,
    ) {
        val appCtx = ctx.applicationContext
        PcNotifier.ensureChannels(appCtx)
        val safeName = fileName.ifBlank { "Attachment" }
        val indeterminate = savingToDevice || totalBytes <= 0L
        val pct = if (!indeterminate && totalBytes > 0L) {
            ((bytesDownloaded.coerceAtLeast(0L) * 100L) / totalBytes).toInt().coerceIn(0, 100)
        } else {
            0
        }
        val title = if (savingToDevice) "Saving $safeName" else "Downloading $safeName"
        val subtitle = when {
            savingToDevice -> "Saving to device…"
            !indeterminate -> "$pct% · ${formatDownloadBytes(bytesDownloaded)} / ${formatDownloadBytes(totalBytes)}"
            bytesDownloaded > 0L -> "${formatDownloadBytes(bytesDownloaded)} downloaded"
            else -> "Starting download…"
        }

        val builder = NotificationCompat.Builder(appCtx, PcNotifier.CH_DOWNLOADS)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setProgress(100, pct, indeterminate)
            .setContentIntent(chatDeepLinkIntent(appCtx, attachmentId))

        notifySafe(appCtx, tagFor(attachmentId), builder)
    }

    fun showComplete(
        ctx: Context,
        attachmentId: String,
        fileName: String,
        destinationLabel: String,
        openUri: Uri?,
        mimeType: String?,
    ) {
        val appCtx = ctx.applicationContext
        PcNotifier.ensureChannels(appCtx)
        val safeName = fileName.ifBlank { "Attachment" }
        val subtitle = if (openUri != null) {
            "Saved to $destinationLabel · Tap to open"
        } else {
            "Saved to $destinationLabel"
        }
        val contentIntent = if (openUri != null) {
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(openUri, mimeType?.takeIf { it.isNotBlank() } ?: "*/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            PendingIntent.getActivity(
                appCtx,
                ("chat_dl_open_$attachmentId").hashCode(),
                viewIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        } else {
            chatDeepLinkIntent(appCtx, attachmentId)
        }

        val builder = NotificationCompat.Builder(appCtx, PcNotifier.CH_DOWNLOADS)
            .setSmallIcon(resolveNotificationIcon(appCtx))
            .setContentTitle("Saved $safeName")
            .setContentText(subtitle)
            .setOngoing(false)
            .setAutoCancel(true)
            .setProgress(0, 0, false)
            .setContentIntent(contentIntent)

        notifySafe(appCtx, tagFor(attachmentId), builder)
    }

    fun showError(
        ctx: Context,
        attachmentId: String,
        fileName: String,
        errorText: String,
    ) {
        val appCtx = ctx.applicationContext
        PcNotifier.ensureChannels(appCtx)
        val safeName = fileName.ifBlank { "Attachment" }
        val detail = errorText.trim().ifEmpty { "Couldn't download file" }
        val body = "$safeName · $detail"

        val builder = NotificationCompat.Builder(appCtx, PcNotifier.CH_DOWNLOADS)
            .setSmallIcon(resolveNotificationIcon(appCtx))
            .setContentTitle("Download failed")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setOngoing(false)
            .setAutoCancel(true)
            .setProgress(0, 0, false)
            .setContentIntent(chatDeepLinkIntent(appCtx, attachmentId))

        notifySafe(appCtx, tagFor(attachmentId), builder)
    }

    fun cancel(ctx: Context, attachmentId: String) {
        runCatching {
            NotificationManagerCompat.from(ctx.applicationContext)
                .cancel(tagFor(attachmentId), ID_CHAT_DOWNLOAD)
        }
    }

    internal fun formatDownloadBytes(bytes: Long): String {
        val b = bytes.coerceAtLeast(0L)
        if (b < 1024L) return "$b B"
        val kb = b / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.0f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
        return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }

    private fun tagFor(attachmentId: String): String = "$TAG_PREFIX$attachmentId"

    private fun chatDeepLinkIntent(ctx: Context, attachmentId: String): PendingIntent {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("pccontrol://chat"))
            .setPackage(ctx.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(
            ctx,
            ("chat_dl_chat_$attachmentId").hashCode(),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun notifySafe(ctx: Context, tag: String, builder: NotificationCompat.Builder) {
        try {
            NotificationManagerCompat.from(ctx).notify(tag, ID_CHAT_DOWNLOAD, builder.build())
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS denied on Android 13+; in-app progress UI still runs normally.
        }
    }
}
