package com.neekhar.pccontrol.feature.places

import android.content.Context
import android.net.Uri
import com.neekhar.pccontrol.core.network.PcApiClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Null is sent as an explicit null, which takes the answer back. */
internal fun doAgainBody(answer: Boolean?) = buildJsonObject { put("do_again", JsonPrimitive(answer)) }

class ActivitiesRepository(private val api: PcApiClient) {
    suspend fun list(sort: String) = withContext(Dispatchers.Default) {
        api.getJson<ActivitiesResponse>("$ACTIVITIES_PATH?sort=${encode(sort)}", retryOnTransportError = true)
    }

    suspend fun get(id: Long) = withContext(Dispatchers.Default) {
        api.getJson<ActivityResponse>("$ACTIVITIES_PATH/$id")
    }

    suspend fun create(body: ActivityRequest) = api.postJson<ActivityRequest, ActivityResponse>(ACTIVITIES_PATH, body)

    suspend fun patch(id: Long, body: ActivityRequest) =
        api.patchJson<ActivityRequest, ActivityResponse>("$ACTIVITIES_PATH/$id", body)

    suspend fun patch(id: Long, body: JsonObject) =
        api.patchJson<JsonObject, ActivityResponse>("$ACTIVITIES_PATH/$id", body)

    suspend fun delete(id: Long) = api.deleteJson<DeleteActivityResponse>("$ACTIVITIES_PATH/$id")

    suspend fun addComment(id: Long, body: String) =
        api.postJson<CommentRequest, ActivityResponse>("$ACTIVITIES_PATH/$id/comments", CommentRequest(body))

    suspend fun deleteComment(id: Long, commentId: Long) =
        api.deleteJson<ActivityResponse>("$ACTIVITIES_PATH/$id/comments/$commentId")

    suspend fun resolve(text: String) = api.postJson<ResolveUrlRequest, ResolveActivityResponse>(
        "$ACTIVITIES_PATH/resolve", ResolveUrlRequest(text), timeoutMs = 25_000L)

    suspend fun upload(context: Context, id: Long, uris: List<Uri>, progress: (String) -> Unit) =
        withPhotoBatch(context, uris, progress) { body ->
            api.postMultipart<ActivityResponse>(
                "$ACTIVITIES_PATH/$id/photos", body, timeoutMs = 120_000L,
                onProgress = { sent, total ->
                    progress(if (sent == total) "Saving photos…" else "Uploading · ${sent * 100 / total}%")
                },
            )
        }

    suspend fun patchPhoto(id: Long, photoId: Long, patch: JsonObject) =
        api.patchJson<JsonObject, ActivityResponse>("$ACTIVITIES_PATH/$id/photos/$photoId", patch)

    suspend fun deletePhoto(id: Long, photoId: Long) =
        api.deleteJson<ActivityResponse>("$ACTIVITIES_PATH/$id/photos/$photoId")

    /** Only our own photos, so credentials never leave the API. */
    fun image(path: String) = if (path.startsWith("$ACTIVITIES_PATH/")) api.resolveAuthenticatedImage(path) else null
}
