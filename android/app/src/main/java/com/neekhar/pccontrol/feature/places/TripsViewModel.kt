package com.neekhar.pccontrol.feature.places

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.neekhar.pccontrol.core.network.ApiResult
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import java.io.File

@Immutable
data class TripsState(
    val filters: TripsFilters = TripsFilters(),
    val trips: List<Trip> = emptyList(),
    val loaded: Boolean = false,
    val loading: Boolean = true,
    val loadError: String? = null,
    val opening: Boolean = false,
    val selected: Trip? = null,
    val editor: TripEditor? = null,
    val ticket: TicketEditor? = null,
    val busy: Boolean = false,
    val error: String? = null,
) {
    fun replace(trip: Trip): TripsState = copy(
        trips = trips.replacingCard(trip, tripOrder),
        selected = if (selected?.id == trip.id) trip else selected,
    )
}

/**
 * The Trips chapter. Reads and writes follow the same rules as [PlacesViewModel]. [amrita] is the partner: she never
 * receives a hidden trip, and only Ayush (the admin) sees the surprise switch.
 */
class TripsViewModel(
    private val repository: TripsRepository,
    val amrita: Boolean,
) : ViewModel(), ImageSource {
    private val mutable = MutableStateFlow(TripsState())
    val uiState = mutable.asStateFlow()
    private var state: TripsState
        get() = mutable.value
        set(value) { mutable.value = value }

    private val reads = BoardRefresh()
    private var detailJob: Job? = null

    private val progress = MutableStateFlow<String?>(null)
    val uploadProgress = progress.asStateFlow()

    val admin get() = !amrita

    override fun image(path: String) = repository.image(path)

    // ------------------------------------------------------------ board

    fun switchTab(status: TripStatus?) = filter(state.filters.copy(status = status))

    fun filter(filters: TripsFilters) {
        state = state.copy(filters = filters, error = null)
    }

    fun retry() {
        state = state.copy(error = null)
        reads.invalidate()
        refresh()
    }

    fun refresh() {
        if (!reads.request(state.busy)) return
        state = state.copy(loading = true, loadError = null)
        reads.job = viewModelScope.launch {
            val result = repository.list()
            if (!isActive) return@launch
            state = when (result) {
                is ApiResult.Success -> {
                    reads.loaded()
                    val rows = result.data.trips.sortedWith(tripOrder)
                    state.copy(
                        trips = rows, loading = false, loaded = true,
                        // A trip that was just hidden (or deleted) elsewhere closes here too.
                        selected = state.selected?.let { selected -> rows.find { it.id == selected.id } },
                    )
                }
                is ApiResult.Error -> state.copy(loading = false, loadError = result.message)
            }
        }
    }

    fun open(id: Long, card: Trip? = null) {
        if (state.busy) return
        detailJob?.cancel()
        val cached = state.trips.find { it.id == id } ?: card
        state = state.copy(selected = cached, editor = null, ticket = null, opening = cached == null, error = null)
        if (cached != null) {
            refresh()
            return
        }
        detailJob = viewModelScope.launch {
            reads.job?.join()
            val fromList = state.trips.find { it.id == id }
            if (fromList != null) {
                state = state.copy(selected = fromList, opening = false)
                return@launch
            }
            val result = repository.get(id)
            if (!isActive) return@launch
            state = when (result) {
                is ApiResult.Success -> state.replace(result.data.trip).copy(selected = result.data.trip, opening = false)
                is ApiResult.Error -> state.copy(error = result.message, opening = false)
            }
        }
    }

    /** Closes the top sheet: the ticket editor, then the trip editor, then the trip. */
    fun dismiss() {
        detailJob?.cancel()
        state = when {
            state.ticket != null -> state.copy(ticket = null, error = null)
            state.editor != null -> state.copy(editor = null, error = null)
            else -> state.copy(selected = null, opening = false, error = null)
        }
    }

    // ------------------------------------------------------------ trip editor

    fun add() {
        detailJob?.cancel()
        state = state.copy(selected = null, opening = false, error = null, ticket = null,
            editor = TripEditor(fields = TripRequest(status = state.filters.status ?: TripStatus.Planned)))
    }

    fun edit(trip: Trip) {
        detailJob?.cancel()
        state = state.copy(error = null, editor = TripEditor.of(trip))
    }

    fun change(fields: TripRequest) {
        state = state.copy(editor = state.editor?.copy(fields = fields), error = null)
    }

    fun save() {
        val editor = state.editor ?: return
        if (editor.fields.title.isNullOrBlank() || !editor.datesValid) return
        val request = editor.request()
        if (request == TripRequest()) return dismiss()
        val id = editor.original?.id
        write(
            call = { if (id == null) repository.create(request) else repository.patch(id, request) },
            success = { result ->
                if (state.editor === editor) {
                    state = state.copy(editor = null)
                    // A new trip opens straight away, ready for its tickets.
                    if (id == null) state = state.copy(selected = result.trip, filters = state.filters.copy(status = null))
                }
            },
        )
    }

    // ------------------------------------------------------------ trip writes

    fun rate(trip: Trip, hearts: Int) {
        val next = hearts.takeUnless { it == trip.rating(amrita) }
        write(optimistic = trip.withRating(amrita, next), call = { repository.patch(trip.id, TripRequest(rating = next ?: 0)) })
    }

    fun setStatus(trip: Trip, status: TripStatus) {
        if (status == trip.status) return
        write(optimistic = trip.copy(status = status), call = { repository.patch(trip.id, TripRequest(status = status)) })
    }

    fun pin(trip: Trip) = write(
        optimistic = trip.copy(pinned = !trip.pinned),
        call = { repository.patch(trip.id, TripRequest(pinned = !trip.pinned)) },
    )

    /** Admin only: keep a trip (and its tickets) from the partner until it's flipped back. */
    fun setHidden(trip: Trip, hidden: Boolean) {
        if (!admin || hidden == trip.hiddenFromPartner) return
        write(optimistic = trip.copy(hiddenFromPartner = hidden),
            call = { repository.patch(trip.id, TripRequest(hiddenFromPartner = hidden)) })
    }

    fun comment(trip: Trip, body: String, done: () -> Unit) {
        if (body.isBlank()) return
        write(optimistic = trip.copy(comments = trip.comments + pendingComment(body, amrita)),
            call = { repository.addComment(trip.id, body.trim()) }, success = { done() })
    }

    fun deleteComment(trip: Trip, comment: Comment) = write(
        optimistic = trip.copy(comments = trip.comments.filterNot { it.id == comment.id }),
        call = { repository.deleteComment(trip.id, comment.id) },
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

    fun patchPhoto(trip: Trip, photo: PlacePhoto, body: JsonObject) =
        write(call = { repository.patchPhoto(trip.id, photo.id, body) })

    fun deletePhoto(trip: Trip, photo: PlacePhoto) = write(call = { repository.deletePhoto(trip.id, photo.id) })

    fun delete(trip: Trip) {
        mutate(call = { repository.delete(trip.id) }) { result ->
            state = state.copy(
                selected = state.selected?.takeUnless { it.id == result.deleted },
                trips = state.trips.filterNot { it.id == result.deleted },
            )
        }
    }

    // ------------------------------------------------------------ tickets & bookings

    fun addTicket(trip: Trip) {
        state = state.copy(ticket = TicketEditor(trip.id), error = null)
    }

    fun editTicket(ticket: Ticket) {
        state = state.copy(ticket = TicketEditor.of(ticket), error = null)
    }

    fun changeTicket(fields: TicketRequest) {
        state = state.copy(ticket = state.ticket?.copy(fields = fields), error = null)
    }

    fun saveTicket() {
        val editor = state.ticket ?: return
        if (editor.fields.title.isNullOrBlank() || !editor.priceValid) return
        val request = editor.request()
        val ticketId = editor.original?.id
        if (ticketId != null && request == TicketRequest()) {
            state = state.copy(ticket = null)
            return
        }
        mutate(call = {
            if (ticketId == null) repository.addTicket(editor.tripId, request)
            else repository.patchTicket(editor.tripId, ticketId, request)
        }) { result ->
            state = state.replace(result.trip)
            if (state.ticket === editor) state = state.copy(ticket = null)
        }
    }

    fun deleteTicket(ticket: Ticket) = write(call = { repository.deleteTicket(ticket.tripId, ticket.id) })

    fun attach(context: Context, ticket: Ticket, uri: Uri) {
        mutate(call = {
            try {
                repository.attach(context, ticket.tripId, ticket.id, uri) { progress.value = it }
            } finally {
                progress.value = null
            }
        }) { result -> state = state.replace(result.trip) }
    }

    fun detach(ticket: Ticket) {
        mutate(call = { repository.detach(ticket.tripId, ticket.id) }) { result -> state = state.replace(result.trip) }
    }

    /** Fetches an attachment to the cache so it can be handed to a viewer app. */
    suspend fun download(context: Context, ticket: Ticket): ApiResult<File> = repository.download(context, ticket)

    fun showError(message: String) {
        state = state.copy(error = message)
    }

    // ------------------------------------------------------------ plumbing

    private fun write(
        optimistic: Trip? = null,
        call: suspend () -> ApiResult<TripResponse>,
        success: (TripResponse) -> Unit = {},
    ) = mutate(optimistic, call) { response ->
        state = state.replace(response.trip)
        success(response)
    }

    // List and detail reads must never race a write and undo what was just changed.
    private fun <T> mutate(
        optimistic: Trip? = null,
        call: suspend () -> ApiResult<T>,
        success: (T) -> Unit,
    ) {
        if (state.busy) return
        reads.pause()
        detailJob?.cancel()
        val previous = optimistic?.let { trip ->
            state.selected?.takeIf { it.id == trip.id } ?: state.trips.find { it.id == trip.id }
        }
        state = (optimistic?.let(state::replace) ?: state).copy(busy = true, opening = false, loading = false, error = null)
        viewModelScope.launch {
            when (val result = runBoardWrite(call)) {
                is ApiResult.Error -> state = (previous?.let(state::replace) ?: state).copy(error = result.message)
                is ApiResult.Success -> success(result.data)
            }
            state = state.copy(busy = false)
            if (reads.pending || !state.loaded) refresh()
        }
    }
}
