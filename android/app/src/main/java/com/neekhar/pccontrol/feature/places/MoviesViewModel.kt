package com.neekhar.pccontrol.feature.places

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.neekhar.pccontrol.core.network.ApiResult
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class MoviesState(
    val filters: MoviesFilters = MoviesFilters(),
    val movies: List<Movie> = emptyList(),
    val moves: Map<Long, PlacePatch> = emptyMap(),
    val tonight: Movie? = null,
    val meta: MoviesMeta = MoviesMeta(),
    val loaded: Boolean = false,
    val added: Long? = null, // just created: the canvas still has to travel to it
    val loading: Boolean = true,
    val loadError: String? = null,
    val opening: Boolean = false,
    val selected: Movie? = null,
    val editor: MovieEditor? = null,
    val busy: Boolean = false,
    val error: String? = null,
) {
    // Keep queued drops visible across in-flight writes. Removing a failed move reveals the last saved spot.
    fun positionedMovies() = if (moves.isEmpty()) movies else movies.map { movie ->
        moves[movie.id]?.let { movie.copy(boardX = it.boardX, boardY = it.boardY) } ?: movie
    }

    fun replace(movie: Movie): MoviesState = copy(
        movies = movies.map { if (it.id == movie.id) movie else it },
        selected = if (selected?.id == movie.id) movie else selected,
    )
}

/** The Movies half of the scrapbook. Reads and writes follow the same rules as [PlacesViewModel]. */
class MoviesViewModel(
    private val repository: MoviesRepository,
    val amrita: Boolean,
) : ViewModel(), ImageSource {
    private val mutable = MutableStateFlow(MoviesState())
    val uiState = mutable.asStateFlow()
    private var state: MoviesState
        get() = mutable.value
        set(value) { mutable.value = value }

    private var listJob: Job? = null
    private var detailJob: Job? = null
    private var lookupJob: Job? = null

    override fun image(path: String) = repository.image(path)

    // ------------------------------------------------------------ board

    fun switchTab(status: MovieStatus?) {
        filter(state.filters.copy(status = status, sort = MoviesFilters(status).sort))
    }

    fun filter(filters: MoviesFilters) {
        val resort = filters.sort != state.filters.sort
        state = state.copy(filters = filters, error = null)
        if (resort) refresh()
    }

    fun retry() {
        state = state.copy(error = null)
        refresh()
    }

    fun refresh() {
        listJob?.cancel()
        if (state.busy) return // Every write schedules a fresh query.
        state = state.copy(loading = true, loadError = null)
        listJob = viewModelScope.launch {
            val result = repository.list(state.filters.sort)
            if (!isActive) return@launch
            state = when (result) {
                is ApiResult.Success -> state.copy(
                    movies = result.data.movies, meta = result.data.meta, loading = false, loaded = true,
                    selected = result.data.movies.find { it.id == state.selected?.id } ?: state.selected,
                )
                is ApiResult.Error -> state.copy(loading = false, loadError = result.message)
            }
        }
    }

    fun addedSeen() {
        state = state.copy(added = null)
    }

    fun pickTonight() {
        state = state.copy(tonight = state.movies.pickTonight(state.filters, state.tonight?.id))
    }

    fun closeTonight() {
        state = state.copy(tonight = null)
    }

    fun open(id: Long, movie: Movie? = null) {
        if (state.busy) return
        lookupJob?.cancel()
        detailJob?.cancel()
        state = state.copy(selected = movie, tonight = null, editor = null, opening = movie == null, error = null)
        detailJob = viewModelScope.launch {
            val result = repository.get(id)
            if (!isActive) return@launch
            state = when (result) {
                is ApiResult.Success -> state.replace(result.data.movie).copy(selected = result.data.movie, opening = false)
                is ApiResult.Error -> state.copy(error = result.message, opening = false)
            }
        }
    }

    fun dismiss() {
        lookupJob?.cancel()
        detailJob?.cancel()
        state = if (state.editor != null) state.copy(editor = null, error = null)
        else state.copy(selected = null, error = null)
    }

    // ------------------------------------------------------------ editor

    fun add() {
        detailJob?.cancel()
        state = state.copy(selected = null, opening = false, error = null,
            editor = MovieEditor(fields = MovieRequest(status = state.filters.status ?: MovieStatus.Wanted, kind = MovieKind.Film)))
    }

    /** Typing searches as you go. A pasted link is resolved instead. */
    fun input(text: String) {
        lookupJob?.cancel()
        val editor = state.editor?.typed(text) ?: return
        state = state.copy(editor = editor, error = null)
        if (editor.resolving) resolve(ResolveMovieRequest(url = text.trim()), wait = 350)
        else if (editor.searching) lookupJob = viewModelScope.launch {
            delay(350)
            val result = repository.search(text)
            if (!isActive) return@launch
            val current = state.editor ?: return@launch
            state = state.copy(editor = when (result) {
                is ApiResult.Success -> current.copy(searching = false, results = result.data.results,
                    hint = result.data.warnings.firstOrNull())
                is ApiResult.Error -> current.copy(searching = false, results = emptyList(), hint = result.message)
            })
        }
    }

    fun pick(hit: MovieHit) {
        if (hit.movieId != null) return open(hit.movieId, state.movies.find { it.id == hit.movieId })
        lookupJob?.cancel()
        val editor = state.editor ?: return
        state = state.copy(error = null, editor = editor.picked(hit))
        resolve(ResolveMovieRequest(tmdbId = hit.tmdbId, kind = hit.kind))
    }

    private fun resolve(request: ResolveMovieRequest, wait: Long = 0) {
        lookupJob = viewModelScope.launch {
            delay(wait)
            val result = repository.resolve(request)
            if (!isActive) return@launch
            val current = state.editor ?: return@launch
            state = state.copy(editor = when (result) {
                is ApiResult.Success -> current.resolved(result.data)
                is ApiResult.Error -> current.copy(resolving = false, hint = result.message)
            })
        }
    }

    fun edit(movie: Movie) {
        detailJob?.cancel()
        val fields = MovieRequest(
            title = movie.title, status = movie.status, kind = movie.kind, year = movie.year, runtime = movie.runtime,
            director = movie.director, imdbUrl = movie.imdbUrl, letterboxdUrl = movie.letterboxdUrl,
            trailerUrl = movie.trailerUrl, watchedAt = movie.watchedAt, where = movie.where, notes = movie.notes,
        )
        state = state.copy(error = null, editor = MovieEditor(
            original = movie, fields = fields, genres = movie.genres.joinToString(", "), poster = movie.poster,
        ))
    }

    fun change(editor: MovieEditor) {
        state = state.copy(editor = editor, error = null)
    }

    fun save() {
        val editor = state.editor ?: return
        if (editor.resolving || editor.fields.title.isNullOrBlank()) return
        val request = editor.request()
        if (request == MovieRequest()) return dismiss()
        lookupJob?.cancel()
        val id = editor.original?.id
        write(
            call = { if (id == null) repository.create(request) else repository.patch(id, request) },
            success = { result ->
                if (state.editor === editor) {
                    val movie = result.movie
                    state = state.copy(editor = null)
                    if (result.duplicate) {
                        state = state.copy(selected = movie, error = "Already in your scrapbook, so here it is.")
                    } else if (id == null) {
                        state = state.copy(filters = MoviesFilters(status = movie.status), movies = state.movies + movie,
                            added = movie.id)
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

    private fun saveNextMove() {
        val (id, position) = state.moves.entries.first()
        mutate(call = { repository.patch(id, position) }, finished = {
            // A second drag on the same card may already have superseded this one.
            if (state.moves[id] == position) state = state.copy(moves = state.moves - id)
        }) { response -> state = state.replace(response.movie) }
    }

    fun rate(movie: Movie, stars: Int) {
        val next = stars.takeUnless { it == movie.rating(amrita) }
        // The API clears a rating with 0.
        write(optimistic = movie.withRating(amrita, next), call = { repository.patch(movie.id, MovieRequest(rating = next ?: 0)) })
    }

    fun patch(movie: Movie, request: MovieRequest) = write(call = { repository.patch(movie.id, request) })

    fun toggle(movie: Movie) =
        patch(movie, MovieRequest(status = if (movie.status == MovieStatus.Watched) MovieStatus.Wanted else MovieStatus.Watched))

    fun pin(movie: Movie) = write(
        optimistic = movie.copy(pinned = !movie.pinned),
        call = { repository.patch(movie.id, MovieRequest(pinned = !movie.pinned)) },
    )

    fun resetPosition(movie: Movie) = move(movie.id, PlacePatch(null, null))

    fun request(movie: Movie) = write(call = { repository.request(movie.id) })

    fun addMoment(movie: Movie, moment: MomentRequest, done: () -> Unit) {
        if (moment.text.isBlank()) return
        write(call = { repository.addMoment(movie.id, moment) }, success = { done() })
    }

    fun deleteMoment(movie: Movie, moment: MovieMoment) = write(call = { repository.deleteMoment(movie.id, moment.id) })

    fun comment(movie: Movie, body: String, done: () -> Unit) {
        if (body.isBlank()) return
        write(call = { repository.addComment(movie.id, body.trim()) }, success = { done() })
    }

    fun deleteComment(movie: Movie, comment: Comment) = write(call = { repository.deleteComment(movie.id, comment.id) })

    fun delete(movie: Movie) {
        mutate(call = { repository.delete(movie.id) }) { result ->
            state = state.copy(
                selected = state.selected?.takeUnless { it.id == result.deleted },
                movies = state.movies.filterNot { it.id == result.deleted },
            )
        }
    }

    private fun write(
        optimistic: Movie? = null,
        call: suspend () -> ApiResult<MovieResponse>,
        success: (MovieResponse) -> Unit = {},
    ) = mutate(optimistic, call) { response ->
        state = state.replace(response.movie)
        success(response)
    }

    // List and detail reads must never race a write and undo what was just changed.
    private fun <T> mutate(
        optimistic: Movie? = null,
        call: suspend () -> ApiResult<T>,
        finished: () -> Unit = {},
        success: (T) -> Unit,
    ) {
        if (state.busy) return
        listJob?.cancel()
        detailJob?.cancel()
        val previous = state.selected?.takeIf { it.id == optimistic?.id }
            ?: state.movies.find { it.id == optimistic?.id }
        state = (optimistic?.let(state::replace) ?: state).copy(busy = true, opening = false, error = null)
        viewModelScope.launch {
            when (val result = call()) {
                is ApiResult.Error -> state = (previous?.let(state::replace) ?: state).copy(error = result.message)
                is ApiResult.Success -> success(result.data)
            }
            finished()
            state = state.copy(busy = false)
            if (state.moves.isEmpty()) refresh() else saveNextMove()
        }
    }
}
