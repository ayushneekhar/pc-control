package com.neekhar.pccontrol.feature.places

import com.neekhar.pccontrol.core.network.PcApiClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

class MoviesRepository(private val api: PcApiClient) {
    suspend fun list(sort: String) = withContext(Dispatchers.Default) {
        api.getJson<MoviesResponse>("$MOVIES_PATH?sort=${encode(sort)}", retryOnTransportError = true)
    }

    suspend fun get(id: Long) = withContext(Dispatchers.Default) {
        api.getJson<MovieResponse>("$MOVIES_PATH/$id")
    }

    suspend fun create(body: MovieRequest) = api.postJson<MovieRequest, MovieResponse>(MOVIES_PATH, body)

    suspend fun patch(id: Long, body: MovieRequest) =
        api.patchJson<MovieRequest, MovieResponse>("$MOVIES_PATH/$id", body)

    suspend fun patch(id: Long, position: PlacePatch) =
        api.patchJson<JsonObject, MovieResponse>("$MOVIES_PATH/$id", position.body())

    suspend fun delete(id: Long) = api.deleteJson<DeleteMovieResponse>("$MOVIES_PATH/$id")

    suspend fun addMoment(id: Long, body: MomentRequest) =
        api.postJson<MomentRequest, MovieResponse>("$MOVIES_PATH/$id/moments", body)

    suspend fun deleteMoment(id: Long, momentId: Long) =
        api.deleteJson<MovieResponse>("$MOVIES_PATH/$id/moments/$momentId")

    suspend fun addComment(id: Long, body: String) =
        api.postJson<CommentRequest, MovieResponse>("$MOVIES_PATH/$id/comments", CommentRequest(body))

    suspend fun deleteComment(id: Long, commentId: Long) =
        api.deleteJson<MovieResponse>("$MOVIES_PATH/$id/comments/$commentId")

    suspend fun search(query: String) = withContext(Dispatchers.Default) {
        api.getJson<MovieSearchResponse>("$MOVIES_PATH/search?q=${encode(query.trim())}")
    }

    suspend fun resolve(body: ResolveMovieRequest) =
        api.postJson<ResolveMovieRequest, ResolveMovieResponse>("$MOVIES_PATH/resolve", body, timeoutMs = 25_000L)

    suspend fun request(id: Long) =
        api.postJson<MovieResponse>("$MOVIES_PATH/$id/request-seerr", bodyJson = "{}", timeoutMs = 25_000L)

    /** Posters always come through our own proxy, so credentials never leave it. */
    fun image(path: String) = if (path.startsWith("$MOVIES_PATH/")) api.resolveAuthenticatedImage(path) else null
}
