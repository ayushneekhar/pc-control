package com.neekhar.pccontrol.feature.places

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
import java.time.LocalDate

@Immutable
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

    fun replace(movie: Movie): MoviesState {
        val previous = movies.find { it.id == movie.id }
        val rows = movies.replacingCard(movie, movieOrder(filters.sort))
        val facetsChanged = previous == null || previous.genres != movie.genres || previous.where != movie.where
        return copy(
            movies = rows, meta = if (facetsChanged) meta.forMovies(rows) else meta,
            selected = if (selected?.id == movie.id) movie else selected,
            tonight = if (tonight?.id == movie.id) movie else tonight,
        )
    }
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

    private val reads = BoardRefresh()
    private var detailJob: Job? = null
    private var lookupJob: Job? = null

    override fun image(path: String) = repository.image(path)

    // ------------------------------------------------------------ board

    fun switchTab(status: MovieStatus?) {
        filter(state.filters.copy(status = status, sort = MoviesFilters(status).sort))
    }

    fun filter(filters: MoviesFilters) {
        val resort = filters.sort != state.filters.sort
        val tabChanged = filters.status != state.filters.status
        state = state.copy(
            filters = filters, error = null,
            movies = if (resort) state.movies.sortedWith(movieOrder(filters.sort)) else state.movies,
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
                    val rows = if (sort == state.filters.sort) result.data.movies
                        else result.data.movies.sortedWith(movieOrder(state.filters.sort))
                    state.copy(
                        movies = rows, loading = false, loaded = true,
                        meta = result.data.meta,
                        tonight = state.tonight?.let { pick -> rows.find { it.id == pick.id } },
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
        val cached = state.movies.find { it.id == id } ?: movie
        state = state.copy(selected = cached, tonight = null, editor = null, opening = cached == null, error = null)
        if (cached != null) {
            refresh()
            return
        }
        detailJob = viewModelScope.launch {
            // A cold deep link often arrives alongside the initial board load.
            reads.job?.join()
            val fromList = state.movies.find { it.id == id }
            if (fromList != null) {
                state = state.copy(selected = fromList, opening = false)
                return@launch
            }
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
        else state.copy(selected = null, opening = false, error = null)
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
                        val filters = MoviesFilters(status = movie.status)
                        state = state.copy(filters = filters, movies = state.movies.sortedWith(movieOrder(filters.sort)),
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

    fun patch(movie: Movie, request: MovieRequest) = write(
        optimistic = request.status?.let { status ->
            if (status == MovieStatus.Wanted) movie.copy(status = status, watchedAt = null, where = null, whereLabel = null)
            else movie.copy(status = status, watchedAt = request.watchedAt ?: movie.watchedAt ?: LocalDate.now().toString())
        },
        call = { repository.patch(movie.id, request) },
    )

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
        write(optimistic = movie.copy(comments = movie.comments + pendingComment(body, amrita)),
            call = { repository.addComment(movie.id, body.trim()) }, success = { done() })
    }

    fun deleteComment(movie: Movie, comment: Comment) = write(
        optimistic = movie.copy(comments = movie.comments.filterNot { it.id == comment.id }),
        call = { repository.deleteComment(movie.id, comment.id) },
    )

    fun delete(movie: Movie) {
        mutate(call = { repository.delete(movie.id) }) { result ->
            val remaining = state.movies.filterNot { it.id == result.deleted }
            state = state.copy(
                selected = state.selected?.takeUnless { it.id == result.deleted },
                movies = remaining, moves = state.moves - result.deleted,
                meta = state.meta.forMovies(remaining),
                tonight = state.tonight?.takeUnless { it.id == result.deleted },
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
        reads.pause()
        detailJob?.cancel()
        val previous = optimistic?.let { card ->
            state.selected?.takeIf { it.id == card.id } ?: state.movies.find { it.id == card.id }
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
