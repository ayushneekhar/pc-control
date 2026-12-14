package com.neekhar.pccontrol.feature.chat

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.core.content.FileProvider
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

/**
 * Opens and saves non-image chat attachments.
 *
 * Files are fetched once into `cacheDir/chat-files/<id>/<name>` (covered by the app FileProvider)
 * and reused afterwards. [busyIds] drives the per-card spinner.
 */
@Stable
class ChatFileController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val download: suspend (url: String, dest: File) -> Unit,
    private val showMessage: (String) -> Unit,
) {
    val busyIds = mutableStateMapOf<String, Boolean>()
    private val locks = ConcurrentHashMap<String, Mutex>()

    fun isBusy(att: ChatAttachment): Boolean = busyIds[att.id] == true

    fun open(att: ChatAttachment) = launchFor(att, "Couldn't open file") { file ->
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
                saveFileToDownloads(file, att)
                showMessage("No app opens ${ChatFileFormat.typeLabel(att.name, att.mimeType)} · Saved to Downloads")
            }
        }
    }

    fun saveToDownloads(att: ChatAttachment) = launchFor(att, "Couldn't save file") { file ->
        saveFileToDownloads(file, att)
        showMessage("Saved to Downloads")
    }

    private fun launchFor(att: ChatAttachment, errorLabel: String, block: suspend (File) -> Unit) {
        if (att.url.isBlank()) {
            showMessage("File is unavailable")
            return
        }
        scope.launch {
            busyIds[att.id] = true
            try {
                block(ensureCached(att))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showMessage(errorLabel)
            } finally {
                busyIds.remove(att.id)
            }
        }
    }

    private suspend fun ensureCached(att: ChatAttachment): File {
        val lock = locks.getOrPut(att.id) { Mutex() }
        return lock.withLock {
            val dest = File(context.cacheDir, ChatFileFormat.cacheRelativePath(att.id, att.name))
            val valid = withContext(Dispatchers.IO) {
                dest.isFile && ChatFileFormat.isCachedCopyValid(dest.length(), att.sizeBytes)
            }
            if (!valid) download(att.url, dest)
            dest
        }
    }

    private fun viewMime(att: ChatAttachment): String =
        ChatFileFormat.resolveViewMime(att.mimeType, att.name) { ext ->
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
        }

    private fun uriFor(file: File): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)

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

    private suspend fun saveFileToDownloads(file: File, att: ChatAttachment): Unit = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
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
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }
}

/** Provided by ChatScreen; null in previews, where file cards render without actions. */
val LocalChatFileController = staticCompositionLocalOf<ChatFileController?> { null }
