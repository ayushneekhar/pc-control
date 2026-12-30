package com.neekhar.pccontrol.feature.places

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.neekhar.pccontrol.core.network.ApiResult
import com.neekhar.pccontrol.core.network.PcApiClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File

internal const val MAX_TICKET_FILE_BYTES = 15L * 1024 * 1024
private const val TICKET_FILES_DIR = "trip-files"
private val TicketMimes = setOf("application/pdf", "image/jpeg", "image/png", "image/webp")

@Serializable
data class TicketResponse(val ticket: Ticket? = null, val trip: Trip)

class TripsRepository(private val api: PcApiClient) {
    suspend fun list() = withContext(Dispatchers.Default) {
        api.getJson<TripsResponse>("$TRIPS_PATH?sort=recent", retryOnTransportError = true)
    }

    suspend fun get(id: Long) = withContext(Dispatchers.Default) { api.getJson<TripResponse>("$TRIPS_PATH/$id") }

    suspend fun create(body: TripRequest) = api.postJson<TripRequest, TripResponse>(TRIPS_PATH, body)

    suspend fun patch(id: Long, body: TripRequest) = api.patchJson<TripRequest, TripResponse>("$TRIPS_PATH/$id", body)

    /** A move on the canvas: `board_x` / `board_y` only, both null for a reset. */
    suspend fun patch(id: Long, body: JsonObject) = api.patchJson<JsonObject, TripResponse>("$TRIPS_PATH/$id", body)

    suspend fun delete(id: Long) = api.deleteJson<DeleteTripResponse>("$TRIPS_PATH/$id")

    suspend fun addComment(id: Long, body: String) =
        api.postJson<CommentRequest, TripResponse>("$TRIPS_PATH/$id/comments", CommentRequest(body))

    suspend fun deleteComment(id: Long, commentId: Long) =
        api.deleteJson<TripResponse>("$TRIPS_PATH/$id/comments/$commentId")

    suspend fun upload(context: Context, id: Long, uris: List<Uri>, progress: (String) -> Unit) =
        withPhotoBatch(context, uris, progress) { body ->
            api.postMultipart<TripResponse>(
                "$TRIPS_PATH/$id/photos", body, timeoutMs = 120_000L,
                onProgress = { sent, total ->
                    progress(if (sent == total) "Saving photos…" else "Uploading · ${sent * 100 / total}%")
                },
            )
        }

    suspend fun patchPhoto(id: Long, photoId: Long, patch: JsonObject) =
        api.patchJson<JsonObject, TripResponse>("$TRIPS_PATH/$id/photos/$photoId", patch)

    suspend fun deletePhoto(id: Long, photoId: Long) = api.deleteJson<TripResponse>("$TRIPS_PATH/$id/photos/$photoId")

    // ------------------------------------------------------------ tickets

    suspend fun addTicket(id: Long, body: TicketRequest) =
        api.postJson<TicketRequest, TicketResponse>("$TRIPS_PATH/$id/tickets", body)

    suspend fun patchTicket(id: Long, ticketId: Long, body: TicketRequest) =
        api.patchJson<TicketRequest, TicketResponse>("$TRIPS_PATH/$id/tickets/$ticketId", body)

    suspend fun deleteTicket(id: Long, ticketId: Long) =
        api.deleteJson<TripResponse>("$TRIPS_PATH/$id/tickets/$ticketId")

    suspend fun detach(id: Long, ticketId: Long) =
        api.deleteJson<TicketResponse>("$TRIPS_PATH/$id/tickets/$ticketId/file")

    /** Sends one picked PDF or image as the ticket's attachment, replacing any earlier one. */
    suspend fun attach(context: Context, id: Long, ticketId: Long, uri: Uri, progress: (String) -> Unit): ApiResult<TicketResponse> =
        withContext(Dispatchers.IO) {
            try {
                val body = ticketFileBody(context, uri)
                progress("Uploading…")
                api.postMultipart<TicketResponse>(
                    "$TRIPS_PATH/$id/tickets/$ticketId/file", body, timeoutMs = 120_000L,
                    onProgress = { sent, total ->
                        progress(if (sent == total) "Saving…" else "Uploading · ${sent * 100 / total}%")
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ApiResult.Error(0, e.message ?: "Couldn’t attach that file.", cause = e)
            }
        }

    /** Reads a picked confirmation on the server into ticket fields. Nothing is stored. */
    suspend fun parseTicket(context: Context, uri: Uri): ApiResult<ParsedTicket> = withContext(Dispatchers.IO) {
        try {
            api.postMultipart<ParsedTicket>("$TRIPS_PATH/parse-ticket", ticketFileBody(context, uri), timeoutMs = 90_000L)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ApiResult.Error(0, e.message ?: "Couldn’t read that file.", cause = e)
        }
    }

    /** The picked file's name, for the chip in the ticket editor. */
    suspend fun displayName(context: Context, uri: Uri): String = withContext(Dispatchers.IO) {
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: "ticket"
    }

    /** One `file` part holding a picked PDF or image, checked for type and the 15 MB limit. Call off the main thread. */
    private fun ticketFileBody(context: Context, uri: Uri): MultipartBody {
        val resolver = context.contentResolver
        val mime = resolver.getType(uri)?.lowercase()
        require(mime == null || mime in TicketMimes) { "Attach a PDF, JPEG, PNG or WebP file." }
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: "ticket"
        val bytes = resolver.openInputStream(uri)?.use { input ->
            val buffer = ByteArray(64 * 1024)
            val out = java.io.ByteArrayOutputStream()
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
                require(out.size() <= MAX_TICKET_FILE_BYTES) { "Attachments can be at most 15 MB." }
            }
            out.toByteArray()
        } ?: error("Couldn’t read that file.")
        require(bytes.isNotEmpty()) { "That file is empty." }
        return MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", name, bytes.toRequestBody((mime ?: "application/octet-stream").toMediaType()))
            .build()
    }

    /**
     * Downloads an attachment into `cacheDir/trip-files/<trip>/<ticket>/<name>` (covered by the FileProvider
     * `cache_root` path) so another app can open it.
     */
    suspend fun download(context: Context, ticket: Ticket): ApiResult<File> {
        val file = ticket.file ?: return ApiResult.Error(0, "This ticket has no attachment.")
        val safe = file.name.replace(Regex("[^A-Za-z0-9._ -]"), "_").take(120).ifBlank { "ticket" }
        val dest = File(context.cacheDir, "$TICKET_FILES_DIR/${ticket.tripId}/${ticket.id}/$safe")
        return when (val res = api.getBytes(file.url, timeoutMs = 60_000L)) {
            is ApiResult.Error -> res
            is ApiResult.Success -> withContext(Dispatchers.IO) {
                val saved: ApiResult<File> = try {
                    dest.parentFile?.let { parent ->
                        parent.deleteRecursively()
                        parent.mkdirs()
                    }
                    dest.writeBytes(res.data)
                    ApiResult.Success(dest)
                } catch (e: Exception) {
                    ApiResult.Error(0, "Couldn’t save the attachment.", cause = e)
                }
                saved
            }
        }
    }

    /** Only our own photos, so credentials never leave the API. */
    fun image(path: String) = if (path.startsWith("$TRIPS_PATH/")) api.resolveAuthenticatedImage(path) else null
}
