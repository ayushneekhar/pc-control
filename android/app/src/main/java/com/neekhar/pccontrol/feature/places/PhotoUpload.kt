package com.neekhar.pccontrol.feature.places

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.ExifInterface
import android.net.Uri
import com.neekhar.pccontrol.core.network.ApiResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File
import kotlin.math.roundToInt

internal const val MAX_PHOTOS = 10
private const val MAX_BATCH_BYTES = 40_000_000L
private const val MAX_EDGE = 1920

internal fun photoDimensions(width: Int, height: Int): Pair<Int, Int> {
    val scale = minOf(1.0, MAX_EDGE.toDouble() / maxOf(width, height))
    return (width * scale).roundToInt().coerceAtLeast(1) to (height * scale).roundToInt().coerceAtLeast(1)
}

// Decode one sampled, orientation-corrected image at a time. Stream the resulting files
// to OkHttp so even a full picker selection never needs ten bitmaps or a 40 MB byte array.
internal suspend fun withPhotoBatch(
    context: Context,
    uris: List<Uri>,
    progress: (String) -> Unit,
    send: suspend (MultipartBody) -> ApiResult<PlaceResponse>,
): ApiResult<PlaceResponse> = withContext(Dispatchers.IO) {
    val files = mutableListOf<File>()
    try {
        require(uris.size in 1..MAX_PHOTOS) { "Choose up to $MAX_PHOTOS photos." }
        val form = MultipartBody.Builder().setType(MultipartBody.FORM)
        uris.forEachIndexed { index, uri ->
            ensureActive()
            progress("Preparing photo ${index + 1} of ${uris.size}…")
            val file = File.createTempFile("places-", ".jpg", context.cacheDir)
            files.add(file)
            compressPhoto(context, uri, file)
            form.addFormDataPart("file", "photo-${index + 1}.jpg", file.asRequestBody("image/jpeg".toMediaType()))
        }
        val body = form.build()
        require(body.contentLength() in 1..MAX_BATCH_BYTES) { "Choose fewer photos to stay under 40 MB." }
        ensureActive()
        progress("Uploading…")
        send(body)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ApiResult.Error(0, e.message ?: "Couldn’t prepare these photos.", cause = e)
    } finally {
        files.forEach { it.delete() }
    }
}

private fun compressPhoto(context: Context, uri: Uri, file: File) {
    val resolver = context.contentResolver
    val source = ImageDecoder.createSource(resolver, uri)
    val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        val (width, height) = photoDimensions(info.size.width, info.size.height)
        decoder.setTargetSize(width, height)
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }
    try {
        for (quality in listOf(88, 76, 60)) {
            file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, quality, it)) }
            if (file.length() < MAX_BATCH_BYTES / MAX_PHOTOS - 4096) break
        }
    } finally {
        bitmap.recycle()
    }
    // Retain only the original capture time for the server's taken_at field, never GPS.
    runCatching {
        val original = resolver.openInputStream(uri)?.use { ExifInterface(it) } ?: return
        val time = original.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) ?: return
        val output = ExifInterface(file.absolutePath)
        output.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, time)
        original.getAttribute("OffsetTimeOriginal")?.let { output.setAttribute("OffsetTimeOriginal", it) }
        output.saveAttributes()
    }
    require(file.length() in 1..15_000_000L) { "Photo exceeds the 15 MB file limit." }
}
