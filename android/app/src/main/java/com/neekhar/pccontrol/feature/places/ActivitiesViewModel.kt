package com.neekhar.pccontrol.feature.places

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.neekhar.pccontrol.core.network.ApiResult
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import java.time.LocalDate

/** The idea a [Shuffle] came up with. */
@Immutable
data class Dealt(val shuffle: Shuffle, val idea: Adventure)

@Immutable
data class ActivitiesState(
    val filters: ActivitiesFilters = ActivitiesFilters(),
    val activities: List<Adventure> = emptyList(),
    val moves: Map<Long, PlacePatch> = emptyMap(),
    val dealt: Dealt? = null,
    val loaded: Boolean = false,
    val added: Long? = null, // just created: the canvas still has to travel to it
    val loading: Boolean = true,
    val loadError: String? = null,
    val opening: Boolean = false,
    val selected: Adventure? = null,
    val editor: ActivityEditor? = null,
    val busy: Boolean = false,
    val error: String? = null,
) {
    // Keep queued drops visible across in-flight writes. Removing a failed move reveals the last saved spot.
    fun positioned() = if (moves.isEmpty()) activities else activities.map { card ->
        moves[card.id]?.let { card.copy(boardX = it.boardX, boardY = it.boardY) } ?: card
    }

    fun replace(card: Adventure): ActivitiesState = copy(
        activities = activities.replacingCard(card, adventureOrder(filters.sort)),
        dealt = dealt?.let { if (it.idea.id == card.id) it.copy(idea = card) else it },
        selected = if (selected?.id == card.id) card else selected,
    )
}

/** The Activities chapter. Reads and writes follow the same rules as [PlacesViewModel]. */
class ActivitiesViewModel(
    private val repository: ActivitiesRepository,
    val amrita: Boolean,
) : ViewModel(), ImageSource {
    private val mutable = MutableStateFlow(ActivitiesState())
    val uiState = mutable.asStateFlow()
    private var state: ActivitiesState
        get() = mutable.value
        set(value) { mutable.value = value }

    private val reads = BoardRefresh()
    private var detailJob: Job? = null
    private var resolveJob: Job? = null

    private val progress = MutableStateFlow<String?>(null)
    val uploadProgress = progress.asStateFlow()

    override fun image(path: String) = repository.image(path)

    // ------------------------------------------------------------ board

    fun switchTab(status: AdventureStatus?) {
        filter(state.filters.copy(status = status, sort = ActivitiesFilters(status).sort))
    }

    fun filter(filters: ActivitiesFilters) {
        val resort = filters.sort != state.filters.sort
        val tabChanged = filters.status != state.filters.status
        state = state.copy(
            filters = filters, error = null,
            activities = if (resort) state.activities.sortedWith(adventureOrder(filters.sort)) else state.activities,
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
            val result = repository.list(sort)
            if (!isActive) return@launch
            state = when (result) {
                is ApiResult.Success -> {
                    reads.loaded()
                    val rows = if (sort == state.filters.sort) result.data.activities
                        else result.data.activities.sortedWith(adventureOrder(state.filters.sort))
                    state.copy(
                        activities = rows, loading = false, loaded = true,
                        dealt = state.dealt?.let { deal ->
                            rows.find { it.id == deal.idea.id }?.let { deal.copy(idea = it) }
                        },
                        selected = state.selected?.let { selected -> rows.find { it.id == selected.id } },
                    )
                }
                is ApiResult.Error -> state.copy(loading = false, loadError = result.message)
            }
        }
    }

    fun addedSeen() {
        state = state.copy(added = null)
    }

    fun deal(shuffle: Shuffle) {
        val idea = state.activities.deal(shuffle, state.filters, state.dealt?.idea?.id)
        state = state.copy(dealt = idea?.let { Dealt(shuffle, it) })
    }

    fun closeDeal() {
        state = state.copy(dealt = null)
    }

    fun open(id: Long, card: Adventure? = null) {
        if (state.busy) return
        resolveJob?.cancel()
        detailJob?.cancel()
        val cached = state.activities.find { it.id == id } ?: card
        state = state.copy(selected = cached, dealt = null, editor = null, opening = cached == null, error = null)
        if (cached != null) {
            refresh()
            return
        }
        detailJob = viewModelScope.launch {
            // A cold deep link often arrives alongside the initial board load.
            reads.job?.join()
            val fromList = state.activities.find { it.id == id }
            if (fromList != null) {
                state = state.copy(selected = fromList, opening = false)
                return@launch
            }
            val result = repository.get(id)
            if (!isActive) return@launch
            state = when (result) {
                is ApiResult.Success -> state.replace(result.data.activity).copy(selected = result.data.activity, opening = false)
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

    // ------------------------------------------------------------ editor

    fun add() {
        detailJob?.cancel()
        val editor = ActivityEditor()
        state = state.copy(selected = null, opening = false, error = null,
            editor = editor.copy(fields = editor.fields.copy(status = state.filters.status ?: AdventureStatus.Idea)))
    }

    /** Typing sets the title. A pasted link is resolved instead. */
    fun input(text: String) {
        resolveJob?.cancel()
        val editor = state.editor?.typed(text) ?: return
        state = state.copy(editor = editor, error = null)
        if (editor.resolving) resolveJob = viewModelScope.launch {
            delay(350)
            val result = repository.resolve(text)
            if (!isActive) return@launch
            val current = state.editor ?: return@launch
            state = state.copy(editor = when (result) {
                is ApiResult.Success -> current.resolved(result.data)
                is ApiResult.Error -> current.copy(resolving = false, hint = result.message,
                    fields = current.fields.copy(notes = current.fields.notes ?: text))
            })
        }
    }

    fun edit(card: Adventure) {
        detailJob?.cancel()
        state = state.copy(error = null, editor = ActivityEditor.of(card))
    }

    fun change(fields: ActivityRequest) {
        state = state.copy(editor = state.editor?.copy(fields = fields), error = null)
    }

    fun save() {
        val editor = state.editor ?: return
        if (editor.resolving || editor.fields.title.isNullOrBlank()) return
        val request = editor.request()
        if (request == ActivityRequest()) return dismiss()
        val id = editor.original?.id
        write(
            call = { if (id == null) repository.create(request) else repository.patch(id, request) },
            success = { result ->
                if (state.editor === editor) {
                    val card = result.activity
                    state = state.copy(editor = null)
                    if (id == null) {
                        val filters = ActivitiesFilters(status = card.status)
                        state = state.copy(filters = filters,
                            activities = state.activities.sortedWith(adventureOrder(filters.sort)), added = card.id)
                    }
                }
            },
        )
    }

    // ------------------------------------------------------------ writes

    fun move(id: Long, position: PlacePatch) {
        state = state.copy(moves = state.moves + (id to position))
        if (!state.busy) saveNextMove()
    }

    fun resetPosition(card: Adventure) = move(card.id, PlacePatch(null, null))

    private fun saveNextMove() {
        val (id, position) = state.moves.entries.first()
        mutate(call = { repository.patch(id, position.body()) }, finished = {
            // A second drag on the same card may already have superseded this one.
            if (state.moves[id] == position) state = state.copy(moves = state.moves - id)
        }) { response -> state = state.replace(response.activity) }
    }

    fun rate(card: Adventure, hearts: Int) {
        val next = hearts.takeUnless { it == card.rating(amrita) }
        // The API clears a rating with 0.
        write(optimistic = card.withRating(amrita, next), call = { repository.patch(card.id, ActivityRequest(rating = next ?: 0)) })
    }

    fun doAgain(card: Adventure, answer: Boolean?) =
        write(optimistic = card.copy(doAgain = answer), call = { repository.patch(card.id, doAgainBody(answer)) })

    fun patch(card: Adventure, request: ActivityRequest) = write(
        optimistic = request.status?.let { status ->
            if (status == AdventureStatus.Idea) card.copy(status = status, doneAt = null, doAgain = null)
            else card.copy(status = status, doneAt = request.doneAt ?: card.doneAt ?: LocalDate.now().toString())
        },
        call = { repository.patch(card.id, request) },
    )

    fun toggle(card: Adventure) = patch(card, ActivityRequest(
        status = if (card.status == AdventureStatus.Done) AdventureStatus.Idea else AdventureStatus.Done))

    fun pin(card: Adventure) = write(
        optimistic = card.copy(pinned = !card.pinned),
        call = { repository.patch(card.id, ActivityRequest(pinned = !card.pinned)) },
    )

    fun comment(card: Adventure, body: String, done: () -> Unit) {
        if (body.isBlank()) return
        write(optimistic = card.copy(comments = card.comments + pendingComment(body, amrita)),
            call = { repository.addComment(card.id, body.trim()) }, success = { done() })
    }

    fun deleteComment(card: Adventure, comment: Comment) = write(
        optimistic = card.copy(comments = card.comments.filterNot { it.id == comment.id }),
        call = { repository.deleteComment(card.id, comment.id) },
    )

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

    fun patchPhoto(card: Adventure, photo: PlacePhoto, body: JsonObject) =
        write(call = { repository.patchPhoto(card.id, photo.id, body) })

    fun deletePhoto(card: Adventure, photo: PlacePhoto) = write(call = { repository.deletePhoto(card.id, photo.id) })

    fun delete(card: Adventure) {
        mutate(call = { repository.delete(card.id) }) { result ->
            val remaining = state.activities.filterNot { it.id == result.deleted }
            state = state.copy(
                selected = state.selected?.takeUnless { it.id == result.deleted },
                activities = remaining, moves = state.moves - result.deleted,
                dealt = state.dealt?.takeUnless { it.idea.id == result.deleted },
            )
        }
    }

    private fun write(
        optimistic: Adventure? = null,
        call: suspend () -> ApiResult<ActivityResponse>,
        success: (ActivityResponse) -> Unit = {},
    ) = mutate(optimistic, call) { response ->
        state = state.replace(response.activity)
        success(response)
    }

    // List and detail reads must never race a write and undo what was just changed.
    private fun <T> mutate(
        optimistic: Adventure? = null,
        call: suspend () -> ApiResult<T>,
        finished: () -> Unit = {},
        success: (T) -> Unit,
    ) {
        if (state.busy) return
        reads.pause()
        detailJob?.cancel()
        val previous = optimistic?.let { card ->
            state.selected?.takeIf { it.id == card.id } ?: state.activities.find { it.id == card.id }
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
