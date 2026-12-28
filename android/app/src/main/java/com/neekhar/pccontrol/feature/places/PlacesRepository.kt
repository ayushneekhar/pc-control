package com.neekhar.pccontrol.feature.places

import com.neekhar.pccontrol.core.network.PcApiClient
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject

// A cleared star rating must be sent as an explicit null. Leave the optional "who"
// absent so the authenticated principal always owns the change.
internal val ratingJson = Json { encodeDefaults = false }
internal val clearVerdictBody = buildJsonObject { put("verdict", JsonNull) }

class PlacesRepository(private val api: PcApiClient) {
    suspend fun list(filters: PlacesFilters) =
        api.getJson<PlacesResponse>(filters.path(), retryOnTransportError = true)

    suspend fun get(id: Long) = api.getJson<PlaceResponse>("$PLACES_PATH/$id")

    suspend fun create(body: PlaceRequest) =
        api.postJson<PlaceRequest, PlaceResponse>(PLACES_PATH, body, timeoutMs = 25_000L)

    suspend fun patch(id: Long, body: PlaceRequest) =
        api.patchJson<PlaceRequest, PlaceResponse>("$PLACES_PATH/$id", body, timeoutMs = 25_000L)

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

    suspend fun resolve(text: String) =
        api.postJson<ResolveUrlRequest, ResolveUrlResponse>("$PLACES_PATH/resolve-url", ResolveUrlRequest(text))

    fun thumbnail(place: Place): Pair<String, Map<String, String>>? {
        val path = "$PLACES_PATH/${place.id}/thumbnail"
        val cached = place.thumbnail?.takeIf { it.substringBefore('?') == path } ?: return null
        return api.resolveAuthenticatedImage(cached)
    }
}
