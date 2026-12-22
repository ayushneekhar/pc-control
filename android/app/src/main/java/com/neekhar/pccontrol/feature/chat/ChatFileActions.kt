package com.neekhar.pccontrol.feature.chat

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.core.content.FileProvider
import com.neekhar.pccontrol.core.platform.ChatDownloadNotifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * Live download progress for an in-flight chat attachment transfer.
 * Pure Kotlin so it is easy to render determinately and unit-test on JVM.
 */
@Immutable
data class ChatDownloadProgress(
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = 0L,
    val savingToDevice: Boolean = false,
) {
    /** Progress fraction in `0f..1f` when total length is known and still transferring, else `null`. */
    val fraction: Float?
        get() = if (!savingToDevice && totalBytes > 0L) {
            (bytesDownloaded.coerceAtLeast(0L).toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
        } else {
            null
        }

    /** Integer percentage `0..100` when determinate, else `null`. */
    val percent: Int?
        get() = fraction?.let { (it * 100f).roundToInt().coerceIn(0, 100) }

    /** Compact label for overlay pills on video cards & fullscreen player bars. */
    fun compactLabel(): String = when {
        savingToDevice -> "Saving"
        percent != null -> "${percent}%"
        else -> "…"
    }

    /** Descriptive subtitle for file attachment cards. */
    fun subtitleLabel(): String = when {
        savingToDevice -> "Saving…"
        percent != null -> "Downloading · ${percent}%"
        bytesDownloaded > 0L -> "Downloading · ${ChatLogic.formatAttachmentSize(bytesDownloaded)}"
        else -> "Downloading…"
    }
}

/**
 * Opens and saves non-image chat attachments, and hosts the fullscreen video player state.
 *
 * Files are fetched once into `cacheDir/chat-files/<id>/<name>` (covered by the app FileProvider)
 * and reused afterwards. [downloadProgress] drives determinate/indeterminate in-app progress UI and
 * prevents duplicate concurrent taps. Save actions also mirror chunked progress to Android's
 * `Chat downloads` notification channel.
 */
@Stable
class ChatFileController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val download: suspend (
        url: String,
        dest: File,
        expectedBytes: Long,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ) -> Unit,
    private val showMessage: (String) -> Unit,
) {
    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    val downloadProgress = mutableStateMapOf<String, ChatDownloadProgress>()
    private val locks = ConcurrentHashMap<String, Mutex>()

    fun isBusy(att: ChatAttachment): Boolean = downloadProgress.containsKey(att.id)

    fun progressOf(att: ChatAttachment): ChatDownloadProgress? = downloadProgress[att.id]

    /** Returns the locally cached copy when present and valid, or `null` otherwise. */
    fun cachedFileIfValid(att: ChatAttachment): File? {
        val dest = File(appContext.cacheDir, ChatFileFormat.cacheRelativePath(att.id, att.name))
        return if (dest.isFile && ChatFileFormat.isCachedCopyValid(dest.length(), att.sizeBytes)) {
            dest
        } else {
            null
        }
    }

    /** Video shown in the fullscreen player, or null. */
    var playingVideo by mutableStateOf<ChatAttachment?>(null)
        private set

    fun playVideo(att: ChatAttachment) {
        if (att.url.isBlank()) {
            showMessage("Video is unavailable")
            return
        }
        playingVideo = att
    }

    fun closeVideo() {
        playingVideo = null
    }

    fun saveVideoToGallery(att: ChatAttachment) = launchFor(
        att = att,
        errorLabel = "Couldn't save video",
        notifyDownload = true,
    ) { file ->
        val safeName = ChatFileFormat.safeFileName(att.name)
        val mime = viewMime(att).takeIf { it.startsWith("video/") } ?: "video/mp4"
        markSaving(att, safeName, notifyDownload = true)
        val savedUri = saveFileToMovies(file, att, mime)
        ChatDownloadNotifier.showComplete(
            ctx = appContext,
            attachmentId = att.id,
            fileName = safeName,
            destinationLabel = MOVIES_SUBDIR,
            openUri = savedUri,
            mimeType = mime,
        )
        showMessage("Saved to $MOVIES_SUBDIR")
    }

    fun shareFile(att: ChatAttachment) = launchFor(
        att = att,
        errorLabel = "Couldn't share file",
        notifyDownload = false,
    ) { file ->
        if (!share(uriFor(file), viewMime(att), att.name)) showMessage("No app to share with")
    }

    fun open(att: ChatAttachment) = launchFor(
        att = att,
        errorLabel = "Couldn't open file",
        notifyDownload = false,
    ) { file ->
        val mime = viewMime(att)
        val uri = uriFor(file)
        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(view)
        } catch (_: ActivityNotFoundException) {
            if (share(uri, mime, att.name)) {
                showMessage("No app opens ${ChatFileFormat.typeLabel(att.name, att.mimeType)} files · Sharing instead")
            } else {
                val savedUri = saveFileToDownloads(file, att)
                ChatDownloadNotifier.showComplete(
                    ctx = appContext,
                    attachmentId = att.id,
                    fileName = ChatFileFormat.safeFileName(att.name),
                    destinationLabel = "Downloads",
                    openUri = savedUri,
                    mimeType = mime,
                )
                showMessage("No app opens ${ChatFileFormat.typeLabel(att.name, att.mimeType)} · Saved to Downloads")
            }
        }
    }

    fun saveToDownloads(att: ChatAttachment) = launchFor(
        att = att,
        errorLabel = "Couldn't save file",
        notifyDownload = true,
    ) { file ->
        val safeName = ChatFileFormat.safeFileName(att.name)
        val mime = viewMime(att)
        markSaving(att, safeName, notifyDownload = true)
        val savedUri = saveFileToDownloads(file, att)
        ChatDownloadNotifier.showComplete(
            ctx = appContext,
            attachmentId = att.id,
            fileName = safeName,
            destinationLabel = "Downloads",
            openUri = savedUri,
            mimeType = mime,
        )
        showMessage("Saved to Downloads")
    }

    private fun markSaving(att: ChatAttachment, safeName: String, notifyDownload: Boolean) {
        val total = att.sizeBytes.coerceAtLeast(0L)
        postProgressState(att.id, ChatDownloadProgress(bytesDownloaded = total, totalBytes = total, savingToDevice = true))
        if (notifyDownload) {
            ChatDownloadNotifier.showProgress(
                ctx = appContext,
                attachmentId = att.id,
                fileName = safeName,
                bytesDownloaded = total,
                totalBytes = total,
                savingToDevice = true,
            )
        }
    }

    private fun postProgressState(attId: String, progress: ChatDownloadProgress) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (downloadProgress.containsKey(attId)) {
                downloadProgress[attId] = progress
            }
        } else {
            mainHandler.post {
                if (downloadProgress.containsKey(attId)) {
                    downloadProgress[attId] = progress
                }
            }
        }
    }

    private fun launchFor(
        att: ChatAttachment,
        errorLabel: String,
        notifyDownload: Boolean,
        block: suspend (File) -> Unit,
    ) {
        if (att.url.isBlank()) {
            showMessage("File is unavailable")
            return
        }
        // Synchronous guard prevents rapid double-taps from launching concurrent downloads.
        if (downloadProgress.containsKey(att.id)) return

        val initialTotal = att.sizeBytes.coerceAtLeast(0L)
        val safeName = ChatFileFormat.safeFileName(att.name)
        downloadProgress[att.id] = ChatDownloadProgress(bytesDownloaded = 0L, totalBytes = initialTotal)

        if (notifyDownload) {
            ChatDownloadNotifier.showProgress(
                ctx = appContext,
                attachmentId = att.id,
                fileName = safeName,
                bytesDownloaded = 0L,
                totalBytes = initialTotal,
            )
        }

        val lastNotifMs = AtomicLong(System.currentTimeMillis())

        scope.launch {
            try {
                val file = ensureCached(att) { downloaded, total ->
                    val effectiveTotal = if (total > 0L) total else initialTotal
                    postProgressState(
                        att.id,
                        ChatDownloadProgress(
                            bytesDownloaded = downloaded,
                            totalBytes = effectiveTotal,
                            savingToDevice = false,
                        ),
                    )
                    if (notifyDownload) {
                        val now = System.currentTimeMillis()
                        val prev = lastNotifMs.get()
                        val done = effectiveTotal > 0L && downloaded >= effectiveTotal
                        if (done || now - prev >= NOTIF_PROGRESS_INTERVAL_MS) {
                            if (done || lastNotifMs.compareAndSet(prev, now)) {
                                ChatDownloadNotifier.showProgress(
                                    ctx = appContext,
                                    attachmentId = att.id,
                                    fileName = safeName,
                                    bytesDownloaded = downloaded,
                                    totalBytes = effectiveTotal,
                                    savingToDevice = false,
                                )
                            }
                        }
                    }
                }
                block(file)
            } catch (e: CancellationException) {
                if (notifyDownload) {
                    ChatDownloadNotifier.cancel(appContext, att.id)
                }
                throw e
            } catch (e: Exception) {
                val detail = e.message?.takeIf { it.isNotBlank() } ?: errorLabel
                if (notifyDownload) {
                    ChatDownloadNotifier.showError(appContext, att.id, safeName, detail)
                }
                showMessage(errorLabel)
            } finally {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    downloadProgress.remove(att.id)
                } else {
                    mainHandler.post { downloadProgress.remove(att.id) }
                }
            }
        }
    }

    private suspend fun ensureCached(
        att: ChatAttachment,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): File {
        val lock = locks.getOrPut(att.id) { Mutex() }
        return lock.withLock {
            val dest = File(appContext.cacheDir, ChatFileFormat.cacheRelativePath(att.id, att.name))
            val valid = withContext(Dispatchers.IO) {
                dest.isFile && ChatFileFormat.isCachedCopyValid(dest.length(), att.sizeBytes)
            }
            if (!valid) {
                download(att.url, dest, att.sizeBytes, onProgress)
            }
            dest
        }
    }

    private fun viewMime(att: ChatAttachment): String =
        ChatFileFormat.resolveViewMime(att.mimeType, att.name) { ext ->
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
        }

    private fun uriFor(file: File): Uri =
        FileProvider.getUriForFile(appContext, "${appContext.packageName}.fileprovider", file)

    private fun share(uri: Uri, mime: String, name: String): Boolean {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(send, name).apply {
            if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(chooser)
            true
        } catch (_: ActivityNotFoundException) {
            false
        }
    }

    private suspend fun saveFileToMovies(file: File, att: ChatAttachment, mime: String): Uri =
        withContext(Dispatchers.IO) {
            val resolver = appContext.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, ChatFileFormat.safeFileName(att.name))
                put(MediaStore.Video.Media.MIME_TYPE, mime)
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/PC Control")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("MediaStore insert failed")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    file.inputStream().use { it.copyTo(out) }
                } ?: throw IOException("Could not open Movies entry")
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                uri
            } catch (e: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                throw e
            }
        }

    private suspend fun saveFileToDownloads(file: File, att: ChatAttachment): Uri =
        withContext(Dispatchers.IO) {
            val resolver = appContext.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, ChatFileFormat.safeFileName(att.name))
                put(MediaStore.Downloads.MIME_TYPE, viewMime(att))
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("MediaStore insert failed")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    file.inputStream().use { it.copyTo(out) }
                } ?: throw IOException("Could not open Downloads entry")
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                uri
            } catch (e: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                throw e
            }
        }
}

private const val MOVIES_SUBDIR = "Movies/PC Control"
private const val NOTIF_PROGRESS_INTERVAL_MS = 350L

/** Provided by ChatScreen; null in previews, where file cards render without actions. */
val LocalChatFileController = staticCompositionLocalOf<ChatFileController?> { null }
