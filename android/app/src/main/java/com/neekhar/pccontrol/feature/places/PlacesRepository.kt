package com.neekhar.pccontrol.feature.places

import android.content.Context
import android.net.Uri
import com.neekhar.pccontrol.core.network.PcApiClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.buildJsonObject

// A cleared star rating must be sent as an explicit null. Leave the optional "who"
// absent so the authenticated principal always owns the change.
internal val ratingJson = Json { encodeDefaults = false }
internal val clearVerdictBody = buildJsonObject { put("verdict", JsonNull) }

// Encode first with explicit nulls, then pass the JSON tree through PcApiClient's sparse encoder.
internal fun PlacePatch.body() = Json.encodeToJsonElement(this).jsonObject

class PlacesRepository(private val api: PcApiClient) {
    suspend fun list(filters: PlacesFilters) = withContext(Dispatchers.Default) {
        api.getJson<PlacesResponse>(filters.path(), retryOnTransportError = true)
    }

    suspend fun get(id: Long) = withContext(Dispatchers.Default) {
        api.getJson<PlaceResponse>("$PLACES_PATH/$id")
    }

    suspend fun create(body: PlaceRequest) =
        api.postJson<PlaceRequest, PlaceResponse>(PLACES_PATH, body, timeoutMs = 25_000L)

    suspend fun patch(id: Long, body: PlaceRequest) =
        api.patchJson<PlaceRequest, PlaceResponse>("$PLACES_PATH/$id", body, timeoutMs = 25_000L)

    suspend fun patch(id: Long, position: PlacePatch) =
        api.patchJson<JsonObject, PlaceResponse>("$PLACES_PATH/$id", position.body(), timeoutMs = 25_000L)

    suspend fun delete(id: Long) = api.deleteJson<DeletePlaceResponse>("$PLACES_PATH/$id")

    suspend fun rate(id: Long, body: RateRequest) =
        api.postJson<PlaceResponse>("$PLACES_PATH/$id/rate", bodyJson = ratingJson.encodeToString(body))

    suspend fun addItem(id: Long, body: PlaceItemRequest) =
        api.postJson<PlaceItemRequest, PlaceResponse>("$PLACES_PATH/$id/items", body)

    suspend fun patchItem(id: Long, itemId: Long, body: PlaceItemRequest) =
        api.patchJson<PlaceItemRequest, PlaceResponse>("$PLACES_PATH/$id/items/$itemId", body)

    suspend fun clearVerdict(id: Long, itemId: Long) =
        api.patchJson<JsonObject, PlaceResponse>("$PLACES_PATH/$id/items/$itemId", clearVerdictBody)

    suspend fun deleteItem(id: Long, itemId: Long) =
        api.deleteJson<PlaceResponse>("$PLACES_PATH/$id/items/$itemId")

    suspend fun addComment(id: Long, body: String) =
        api.postJson<CommentRequest, PlaceResponse>("$PLACES_PATH/$id/comments", CommentRequest(body))

    suspend fun deleteComment(id: Long, commentId: Long) =
        api.deleteJson<PlaceResponse>("$PLACES_PATH/$id/comments/$commentId")

    suspend fun resolve(text: String) =
        api.postJson<ResolveUrlRequest, ResolveUrlResponse>("$PLACES_PATH/resolve-url", ResolveUrlRequest(text))

    suspend fun orderAgain() = withContext(Dispatchers.Default) {
        api.getJson<OrderAgainResponse>("$PLACES_PATH/order-again", retryOnTransportError = true)
    }

    suspend fun upload(context: Context, id: Long, uris: List<Uri>, progress: (String) -> Unit) =
        withPhotoBatch(context, uris, progress) { body ->
            api.postMultipart<PlaceResponse>(
                "$PLACES_PATH/$id/photos", body, timeoutMs = 120_000L,
                onProgress = { sent, total ->
                    progress(if (sent == total) "Saving photos…" else "Uploading · ${sent * 100 / total}%")
                },
            )
        }

    suspend fun patchPhoto(photo: PlacePhoto, patch: JsonObject) =
        api.patchJson<JsonObject, PlaceResponse>("$PLACES_PATH/${photo.placeId}/photos/${photo.id}", patch)

    suspend fun deletePhoto(photo: PlacePhoto) =
        api.deleteJson<PlaceResponse>("$PLACES_PATH/${photo.placeId}/photos/${photo.id}")

    fun image(path: String): Pair<String, Map<String, String>>? = when {
        path.startsWith("$PLACES_PATH/") -> api.resolveAuthenticatedImage(path)
        // Remote scrape fallbacks never receive API credentials.
        path.startsWith("https://") -> path to emptyMap()
        else -> null
    }
}

// An absent key leaves the partner's edits alone. Explicit null removes a tag or caption.
internal fun photoTag(id: Long?) = buildJsonObject { put("item_id", JsonPrimitive(id)) }
internal fun photoCaption(text: String) = buildJsonObject { put("caption", JsonPrimitive(text.trim().ifEmpty { null })) }
internal val makeCover = buildJsonObject { put("is_cover", true) }
