package com.neekhar.pccontrol.feature.places

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.neekhar.pccontrol.core.network.ApiResult
import com.neekhar.pccontrol.core.platform.ShareIntentParser
import com.neekhar.pccontrol.core.platform.SharedTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.time.LocalDate

@Immutable
data class PlaceEditor(
    val original: Place? = null,
    val input: String = "",
    val fields: PlaceRequest = PlaceRequest(status = PlaceStatus.Wanted, category = "other", city = "Bengaluru"),
    val resolving: Boolean = false,
    val hasLink: Boolean = false,
    val hint: String? = null,
) {
    fun resolved(response: ResolveUrlResponse): PlaceEditor {
        val s = response.suggestion
        return copy(
            resolving = false,
            hint = response.warnings.firstOrNull() ?: response.preview.title?.takeUnless { it == s.name },
            fields = fields.copy(
                name = s.name, area = s.area, city = s.city, category = s.category ?: "other",
                mapsUrl = s.mapsUrl, instagramUrl = s.instagramUrl, thumbnailUrl = s.thumbnailUrl,
                lat = s.lat, lng = s.lng, notes = s.notes ?: response.url.takeIf { response.source == "web" },
            ),
        )
    }

    // Do not overwrite a partner's concurrent changes to fields we didn't touch.
    fun request(): PlaceRequest {
        val f = fields.copy(name = fields.name?.trim())
        val old = original ?: return f
        return PlaceRequest(
            name = f.name.takeUnless { it == old.name },
            status = f.status.takeUnless { it == old.status },
            category = f.category.takeUnless { it == old.category },
            area = f.area.takeUnless { it == old.area },
            city = f.city.takeUnless { it == old.city },
            mapsUrl = f.mapsUrl.takeUnless { it == old.mapsUrl },
            instagramUrl = f.instagramUrl.takeUnless { it == old.instagramUrl },
            notes = f.notes.takeUnless { it == old.notes },
            visitedAt = f.visitedAt.takeUnless { it == old.visitedAt || f.status != PlaceStatus.Visited },
        )
    }
}

@Immutable
data class PlacesState(
    val filters: PlacesFilters = PlacesFilters(),
    val places: List<Place> = emptyList(),
    val moves: Map<Long, PlacePatch> = emptyMap(),
    val orderAgain: Boolean = false,
    val dishes: List<OrderAgainItem> = emptyList(),
    val shuffleOrder: List<String> = emptyList(),
    val grouped: Boolean = false,
    val opening: Boolean = false,
    val meta: PlacesMeta? = null,
    val loaded: Boolean = false,
    val dishesLoaded: Boolean = false,
    val added: Long? = null, // just created: the canvas still has to travel to it
    val loading: Boolean = true,
    val loadError: String? = null,
    val selected: Place? = null,
    val editor: PlaceEditor? = null,
    val busy: Boolean = false,
    val error: String? = null,
) {
    // Keep queued drops visible across in-flight writes. Removing a failed move reveals the last saved spot.
    fun positionedPlaces() = if (moves.isEmpty()) places else places.map { place ->
        moves[place.id]?.let { place.copy(boardX = it.boardX, boardY = it.boardY) } ?: place
    }

    fun replace(place: Place): PlacesState {
        val previous = places.find { it.id == place.id }
        val rows = places.replacingCard(place, placeOrder(filters.sort))
        val updatedMeta = when {
            meta == null -> null
            previous == null || previous.area != place.area || previous.city != place.city ||
                previous.category != place.category || previous.addedBy != place.addedBy -> meta.forPlaces(rows)
            previous.status == place.status && previous.pinned == place.pinned &&
                previous.photos.size == place.photos.size -> meta
            else -> {
                val visits = when {
                    place.status == previous.status -> 0
                    place.status == PlaceStatus.Visited -> 1
                    else -> -1
                }
                meta.copy(counts = meta.counts.copy(
                    visited = meta.counts.visited + visits, wantToGo = meta.counts.wantToGo - visits,
                    pinned = meta.counts.pinned + place.pinned.compareTo(previous.pinned),
                    photos = meta.counts.photos + place.photos.size - previous.photos.size,
                ))
            }
        }
        return copy(
            places = rows, meta = updatedMeta,
            selected = if (selected?.id == place.id) place else selected,
            dishes = if (orderAgain) rows.lovedDishes() else dishes, dishesLoaded = orderAgain && loaded,
        )
    }
}

class PlacesViewModel(
    private val repository: PlacesRepository,
    val amrita: Boolean,
) : ViewModel(), ImageSource {
    private val mutable = MutableStateFlow(PlacesState())
    val uiState = mutable.asStateFlow()
    private var state: PlacesState
        get() = mutable.value
        set(value) { mutable.value = value }

    private val reads = BoardRefresh()
    private var detailJob: Job? = null
    private var resolveJob: Job? = null

    private val progress = MutableStateFlow<String?>(null)
    val uploadProgress = progress.asStateFlow()

    override fun image(path: String) = repository.image(path)

    fun switchTab(tab: BoardTab) {
        val again = tab == BoardTab.Again
        val sort = if (tab == BoardTab.Visited) "visited" else "recent"
        state = state.copy(
            orderAgain = again, filters = state.filters.copy(status = tab.status, sort = sort),
            places = if (sort == state.filters.sort) state.places else state.places.sortedWith(placeOrder(sort)),
            dishes = if (again && !state.dishesLoaded) state.places.lovedDishes() else state.dishes,
            dishesLoaded = state.dishesLoaded || (again && state.loaded),
            error = null, shuffleOrder = emptyList(),
        )
        refresh()
    }

    fun addedSeen() {
        state = state.copy(added = null)
    }

    fun group() {
        state = state.copy(grouped = !state.grouped)
    }

    fun shuffle() {
        state = state.copy(shuffleOrder = state.dishes.menu(state.filters, state.shuffleOrder).shuffleKeys())
    }

    fun filter(filters: PlacesFilters) {
        val resort = filters.sort != state.filters.sort
        val tabChanged = filters.status != state.filters.status
        state = state.copy(
            filters = filters, error = null,
            places = if (resort) state.places.sortedWith(placeOrder(filters.sort)) else state.places,
        )
        if (resort || tabChanged) refresh()
    }

    fun retry() {
        state = state.copy(error = null)
        reads.invalidate()
        refresh()
    }

    fun refresh() {
        if (!reads.request(state.busy)) return
        val sort = state.filters.sort
        state = state.copy(loading = true, loadError = null)
        reads.job = viewModelScope.launch {
            val result = repository.list(PlacesFilters(status = null, sort = sort))
            if (!isActive) return@launch
            state = when (result) {
                is ApiResult.Success -> {
                    reads.loaded()
                    val rows = if (sort == state.filters.sort) result.data.places
                        else result.data.places.sortedWith(placeOrder(state.filters.sort))
                    state.copy(
                        places = rows, loading = false, loaded = true,
                        meta = result.data.meta,
                        dishes = if (state.orderAgain) rows.lovedDishes() else emptyList(),
                        dishesLoaded = state.orderAgain,
                        selected = state.selected?.let { selected -> rows.find { it.id == selected.id } },
                    )
                }
                is ApiResult.Error -> state.copy(loading = false, loadError = result.message)
            }
        }
    }

    fun open(id: Long, place: Place? = null) {
        if (state.busy) return
        detailJob?.cancel()
        val cached = state.places.find { it.id == id } ?: place
        state = state.copy(selected = cached, opening = cached == null, error = null)
        if (cached != null) {
            refresh()
            return
        }
        detailJob = viewModelScope.launch {
            // A cold deep link often arrives alongside the initial board load.
            reads.job?.join()
            val fromList = state.places.find { it.id == id }
            if (fromList != null) {
                state = state.copy(selected = fromList, opening = false)
                return@launch
            }
            val result = repository.get(id)
            if (!isActive) return@launch
            state = when (result) {
                is ApiResult.Success -> state.replace(result.data.place).copy(selected = result.data.place, opening = false)
                is ApiResult.Error -> state.copy(error = result.message, opening = false)
            }
        }
    }

    fun dismiss() {
        resolveJob?.cancel()
        detailJob?.cancel()
        state = if (state.editor != null) state.copy(editor = null, error = null)
        else state.copy(selected = null, opening = false, error = null)
    }

    fun add(text: String = "") {
        detailJob?.cancel()
        state = state.copy(selected = null, opening = false, editor = PlaceEditor(), error = null)
        input(text, immediate = true)
    }

    fun input(text: String, immediate: Boolean = false) {
        resolveJob?.cancel()
        val url = (ShareIntentParser.parseSharedText(text) as? SharedTarget.WebUrl)?.url
        val previous = state.editor ?: return
        val editor = if (url == null && !previous.hasLink) {
            // Correcting a typed name should keep any area, notes and links already entered.
            previous.copy(input = text, fields = previous.fields.copy(name = text))
        } else {
            PlaceEditor(
                input = text, resolving = url != null, hasLink = url != null,
                fields = PlaceRequest(
                    name = text.takeIf { url == null }, status = previous.fields.status,
                    category = "other", city = "Bengaluru",
                ),
            )
        }
        state = state.copy(editor = editor, error = null)
        if (url == null) return
        resolveJob = viewModelScope.launch {
            if (!immediate) delay(350)
            val result = repository.resolve(text)
            if (!isActive) return@launch
            val current = state.editor ?: return@launch
            val next = when (result) {
                is ApiResult.Success -> current.resolved(result.data)
                is ApiResult.Error -> current.copy(
                    resolving = false, hint = result.message,
                    fields = current.fields.copy(notes = text),
                )
            }
            state = state.copy(editor = next)
        }
    }

    fun edit(place: Place) {
        detailJob?.cancel()
        val fields = PlaceRequest(
            name = place.name, status = place.status, area = place.area, city = place.city,
            category = place.category, notes = place.notes, mapsUrl = place.mapsUrl,
            instagramUrl = place.instagramUrl, visitedAt = place.visitedAt,
        )
        state = state.copy(editor = PlaceEditor(original = place, fields = fields), error = null)
    }

    fun change(fields: PlaceRequest) {
        state = state.copy(editor = state.editor?.copy(fields = fields), error = null)
    }

    fun save() {
        val editor = state.editor ?: return
        val request = editor.request()
        if (editor.resolving || editor.fields.name.isNullOrBlank()) return
        if (request == PlaceRequest()) return dismiss()
        val id = editor.original?.id
        write(
            call = { if (id == null) repository.create(request) else repository.patch(id, request) },
            success = { result ->
                if (state.editor === editor) {
                    state = state.copy(editor = null)
                    if (id == null) {
                        state = state.copy(
                            filters = PlacesFilters(status = result.place.status),
                            places = state.places.sortedWith(placeOrder("recent")), orderAgain = false, added = result.place.id,
                        )
                    }
                }
            },
        )
    }

    fun move(id: Long, position: PlacePatch) {
        state = state.copy(moves = state.moves + (id to position))
        if (!state.busy) saveNextMove()
    }

    private fun saveNextMove() {
        val (id, position) = state.moves.entries.first()
        mutate(call = { repository.patch(id, position) }, finished = {
            // A second drag on the same card may already have superseded this one.
            if (state.moves[id] == position) state = state.copy(moves = state.moves - id)
        }) { response -> state = state.replace(response.place) }
    }

    fun rate(place: Place, stars: Int) {
        val next = stars.takeUnless { it == place.rating(amrita) }
        write(optimistic = place.withRating(amrita, next), call = { repository.rate(place.id, RateRequest(next)) })
    }

    fun toggle(place: Place) {
        val next = if (place.status == PlaceStatus.Visited) PlaceStatus.Wanted else PlaceStatus.Visited
        write(optimistic = place.copy(status = next,
            visitedAt = if (next == PlaceStatus.Visited) LocalDate.now().toString() else null),
            call = { repository.patch(place.id, PlaceRequest(status = next)) })
    }

    fun addItem(place: Place, name: String, done: () -> Unit) {
        if (name.isBlank()) return
        write(call = { repository.addItem(place.id, PlaceItemRequest(name.trim())) }, success = { done() })
    }

    fun comment(place: Place, body: String, done: () -> Unit) {
        if (body.isBlank()) return
        write(optimistic = place.copy(comments = place.comments + pendingComment(body, amrita)),
            call = { repository.addComment(place.id, body.trim()) }, success = { done() })
    }

    fun deleteComment(place: Place, comment: Comment) = write(
        optimistic = place.copy(comments = place.comments.filterNot { it.id == comment.id }),
        call = { repository.deleteComment(place.id, comment.id) },
    )

    fun pin(place: Place) {
        write(optimistic = place.copy(pinned = !place.pinned),
            call = { repository.patch(place.id, PlaceRequest(pinned = !place.pinned)) })
    }

    fun upload(context: Context, id: Long, uris: List<Uri>) {
        if (uris.isEmpty()) return
        write(call = {
            try {
                repository.upload(context, id, uris) { progress.value = it }
            } finally {
                progress.value = null
            }
        })
    }

    fun patchPhoto(photo: PlacePhoto, body: JsonObject) {
        write(call = { repository.patchPhoto(photo, body) })
    }

    fun deletePhoto(photo: PlacePhoto) {
        write(call = { repository.deletePhoto(photo) })
    }

    fun resetPosition(place: Place) = move(place.id, PlacePatch(null, null))

    fun verdict(place: Place, item: PlaceItem) {
        val verdict = nextVerdict(item.verdict)
        val items = place.items.map { if (it.id == item.id) it.copy(verdict = verdict) else it }
        val optimistic = place.copy(items = items, bestDish = items.firstOrNull { it.verdict == Verdict.Loved }?.name)
        write(optimistic = optimistic, call = {
            if (verdict == null) repository.clearVerdict(place.id, item.id)
            else repository.patchItem(place.id, item.id, PlaceItemRequest(verdict = verdict))
        })
    }

    fun deleteItem(place: Place, item: PlaceItem) {
        write(call = { repository.deleteItem(place.id, item.id) })
    }

    fun delete(place: Place) {
        mutate(call = { repository.delete(place.id) }) { result ->
            val remaining = state.places.filterNot { it.id == result.deleted }
            state = state.copy(
                selected = state.selected?.takeUnless { it.id == result.deleted },
                places = remaining, moves = state.moves - result.deleted,
                meta = state.meta?.forPlaces(remaining),
                dishes = state.dishes.filterNot { it.placeId == result.deleted },
            )
        }
    }

    // List/detail reads must never race a write and undo optimistic stars or a new verdict.
    private fun write(
        optimistic: Place? = null,
        call: suspend () -> ApiResult<PlaceResponse>,
        success: (PlaceResponse) -> Unit = {},
    ) = mutate(optimistic, call) { response ->
        state = state.replace(response.place)
        success(response)
    }

    private fun <T> mutate(
        optimistic: Place? = null,
        call: suspend () -> ApiResult<T>,
        finished: () -> Unit = {},
        success: (T) -> Unit,
    ) {
        if (state.busy) return
        reads.pause()
        detailJob?.cancel()
        val previous = optimistic?.let { card ->
            state.selected?.takeIf { it.id == card.id } ?: state.places.find { it.id == card.id }
        }
        state = (optimistic?.let(state::replace) ?: state).copy(busy = true, opening = false, loading = false, error = null)
        viewModelScope.launch {
            when (val result = runBoardWrite(call)) {
                is ApiResult.Error -> state = (previous?.let(state::replace) ?: state).copy(error = result.message)
                is ApiResult.Success -> success(result.data)
            }
            finished()
            state = state.copy(busy = false)
            if (state.moves.isNotEmpty()) saveNextMove()
            else if (reads.pending || !state.loaded) refresh()
        }
    }
}

// Decode responses off Main. Both transport errors and exceptions must reach the rollback path.
internal suspend fun <T> runBoardWrite(call: suspend () -> ApiResult<T>): ApiResult<T> =
    withContext(Dispatchers.Default) {
        try {
            call()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ApiResult.Error(0, e.message ?: "Couldn’t save changes.", cause = e)
        }
    }

/** Main-thread only. Each ViewModel owns one complete board, independent of its local filters. */
internal class BoardRefresh {
    var job: Job? = null
    var pending = false
        private set
    private var lastSuccess: Long? = null
    private val freshnessNanos = 30_000_000_000L

    fun request(busy: Boolean): Boolean {
        if (job?.isActive == true) return false
        if (lastSuccess?.let { System.nanoTime() - it < freshnessNanos } == true) return false
        pending = busy
        return !busy
    }

    fun loaded() {
        lastSuccess = System.nanoTime()
    }

    fun invalidate() {
        lastSuccess = null
    }

    fun pause() {
        if (job?.isActive == true) pending = true
        job?.cancel()
        job = null
    }
}
