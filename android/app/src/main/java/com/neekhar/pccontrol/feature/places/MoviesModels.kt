package com.neekhar.pccontrol.feature.places

import androidx.compose.runtime.Immutable
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.random.Random

internal const val MOVIES_PATH = "/pc/api/movies"

@Serializable
enum class MovieStatus(val label: String) {
    @SerialName("want_to_watch") Wanted("Want to watch"),
    @SerialName("watched") Watched("Watched"),
}

@Serializable
enum class MovieKind(val label: String) {
    @SerialName("movie") Film("Movie"),
    @SerialName("tv") Show("TV"),
}

@Serializable
enum class MomentKind(val label: String, val hint: String) {
    @SerialName("quote") Quote("Quote", "A line we loved"),
    @SerialName("scene") Scene("Scene", "A scene to remember"),
    @SerialName("memory") Memory("Memory", "What we remember about that night"),
}

@Serializable
@Immutable
data class MovieMoment(
    val id: Long,
    val kind: MomentKind,
    val text: String,
    @SerialName("timestamp_hint") val timestamp: String? = null,
    @SerialName("added_by") val addedBy: String,
    @SerialName("added_by_name") val addedByName: String,
    @SerialName("created_at") val createdAt: Long,
)

@Serializable
@Immutable
data class Movie(
    override val id: Long,
    val title: String,
    val status: MovieStatus,
    @SerialName("media_type") val kind: MovieKind,
    @SerialName("tmdb_id") val tmdbId: Long? = null,
    val year: Int? = null,
    @SerialName("runtime_min") val runtime: Int? = null,
    val genres: List<String> = emptyList(),
    @SerialName("director_or_creator") val director: String? = null,
    val poster: String? = null,
    @SerialName("imdb_url") val imdbUrl: String? = null,
    @SerialName("letterboxd_url") val letterboxdUrl: String? = null,
    @SerialName("trailer_url") val trailerUrl: String? = null,
    @SerialName("where_watched") val where: String? = null,
    @SerialName("where_watched_label") val whereLabel: String? = null,
    @SerialName("watched_at") val watchedAt: String? = null,
    @SerialName("rating_ayush") val ratingAyush: Int? = null,
    @SerialName("rating_amrita") val ratingAmrita: Int? = null,
    @SerialName("rating_avg") val ratingAvg: Double? = null,
    val notes: String? = null,
    override val pinned: Boolean = false,
    @SerialName("board_x") override val boardX: Float? = null,
    @SerialName("board_y") override val boardY: Float? = null,
    @SerialName("added_by") val addedBy: String,
    @SerialName("added_by_name") val addedByName: String,
    @SerialName("created_at") val createdAt: Long,
    @SerialName("updated_at") val updatedAt: Long,
    val moments: List<MovieMoment> = emptyList(),
    val comments: List<Comment> = emptyList(),
    @SerialName("jellyfin_available") val onJellyfin: Boolean = false,
    @SerialName("seerr_status") val seerrStatus: String? = null,
) : BoardCard {
    override val lattice get() = if (status == MovieStatus.Wanted) Lattice.Ticket else Lattice.Poster

    /** "2023 · 1h 46m", without whatever is unknown. */
    val facts get() = listOfNotNull(year?.toString(), runtimeText(runtime)).joinToString(" · ")

    val bestMoment get() = moments.firstOrNull { it.kind == MomentKind.Quote } ?: moments.firstOrNull()

    fun rating(amrita: Boolean) = if (amrita) ratingAmrita else ratingAyush

    fun withRating(amrita: Boolean, stars: Int?): Movie {
        val other = rating(!amrita)
        val average = if (stars != null && other != null) (stars + other) / 2.0 else null
        return if (amrita) copy(ratingAmrita = stars, ratingAvg = average)
        else copy(ratingAyush = stars, ratingAvg = average)
    }
}

internal fun runtimeText(minutes: Int?): String? = when {
    minutes == null || minutes <= 0 -> null
    minutes < 60 -> "${minutes}m"
    minutes % 60 == 0 -> "${minutes / 60}h"
    else -> "${minutes / 60}h ${minutes % 60}m"
}

@Serializable
@Immutable
data class MoviesResponse(val movies: List<Movie>, val meta: MoviesMeta)

@Serializable
@Immutable
data class MoviesMeta(
    val genres: List<PlaceCategory> = emptyList(),
    @SerialName("where_watched") val where: List<PlaceCategory> = emptyList(),
)

@Serializable
@Immutable
data class MovieResponse(val movie: Movie, val duplicate: Boolean = false)

@Serializable
@Immutable
data class DeleteMovieResponse(val deleted: Long)

// Create, partial update and resolver suggestion share one shape. Null fields are omitted by PcApiClient;
// an empty string (or 0 for a number) clears a field.
@Serializable
@Immutable
data class MovieRequest(
    val title: String? = null,
    val status: MovieStatus? = null,
    @SerialName("media_type") val kind: MovieKind? = null,
    @SerialName("tmdb_id") val tmdbId: Long? = null,
    val year: Int? = null,
    @SerialName("runtime_min") val runtime: Int? = null,
    val genres: List<String>? = null,
    @SerialName("director_or_creator") val director: String? = null,
    @SerialName("poster_url") val posterUrl: String? = null,
    @SerialName("imdb_url") val imdbUrl: String? = null,
    @SerialName("letterboxd_url") val letterboxdUrl: String? = null,
    @SerialName("trailer_url") val trailerUrl: String? = null,
    @SerialName("where_watched") val where: String? = null,
    @SerialName("watched_at") val watchedAt: String? = null,
    val notes: String? = null,
    val rating: Int? = null,
    val pinned: Boolean? = null,
)

@Serializable
@Immutable
data class MomentRequest(
    val kind: MomentKind,
    val text: String,
    @SerialName("timestamp_hint") val timestamp: String? = null,
)

/** One TMDB search result. [movieId] is set when it is already in the scrapbook. */
@Serializable
@Immutable
data class MovieHit(
    @SerialName("tmdb_id") val tmdbId: Long,
    @SerialName("media_type") val kind: MovieKind,
    val title: String,
    val year: Int? = null,
    val poster: String? = null,
    @SerialName("jellyfin_available") val onJellyfin: Boolean = false,
    @SerialName("movie_id") val movieId: Long? = null,
)

@Serializable
@Immutable
data class MovieSearchResponse(val results: List<MovieHit>, val warnings: List<String> = emptyList())

@Serializable
@Immutable
data class ResolveMovieRequest(
    val url: String? = null,
    @SerialName("tmdb_id") val tmdbId: Long? = null,
    @SerialName("media_type") val kind: MovieKind? = null,
)

@Serializable
@Immutable
data class ResolveMovieResponse(
    val matched: Boolean,
    val suggestion: MovieRequest,
    val poster: String? = null,
    val overview: String? = null,
    @SerialName("jellyfin_available") val onJellyfin: Boolean = false,
    val results: List<MovieHit> = emptyList(),
    val warnings: List<String> = emptyList(),
)

private const val SHORT_FILM_MINUTES = 120

@Immutable
data class MoviesFilters(
    val status: MovieStatus? = MovieStatus.Wanted, // null shows both
    val addedBy: String? = null,
    val kind: MovieKind? = null,
    val genre: String? = null,
    val short: Boolean = false,
    val onJellyfin: Boolean = false,
    val query: String = "",
    val sort: String = if (status == MovieStatus.Watched) "watched" else "recent",
)

// Everything except the status tab, so the counts and the "Pick tonight" pool can use the same filters.
internal fun Movie.matches(filters: MoviesFilters): Boolean {
    if (filters.addedBy != null && addedBy != filters.addedBy) return false
    if (filters.kind != null && kind != filters.kind) return false
    if (filters.genre != null && genres.none { it.equals(filters.genre, ignoreCase = true) }) return false
    if (filters.short && (runtime == null || runtime >= SHORT_FILM_MINUTES)) return false
    if (filters.onJellyfin && !onJellyfin) return false
    val query = filters.query.trim().take(120)
    if (query.isEmpty()) return true
    val fields = listOf(title, director.orEmpty(), notes.orEmpty(), year?.toString().orEmpty()) + genres +
        moments.map { it.text } + comments.map { it.body }
    return fields.joinToString(" ").contains(query, ignoreCase = true)
}

internal fun List<Movie>.tonightPool(filters: MoviesFilters) =
    filter { it.status == MovieStatus.Wanted && it.matches(filters) }

/** A random title from the pool, different from the last pick whenever there is a choice. */
internal fun List<Movie>.pickTonight(filters: MoviesFilters, last: Long?, random: Random = Random.Default): Movie? {
    val pool = tonightPool(filters)
    return pool.filter { it.id != last }.ifEmpty { pool }.randomOrNull(random)
}

private val movieLink = Regex(
    """https?://\S+|\b(?:imdb\.com|letterboxd\.com|boxd\.it|themoviedb\.org|youtube\.com|youtu\.be|instagram\.com)/\S+|^\s*tt\d{6,10}\s*$""",
    RegexOption.IGNORE_CASE,
)

private val videoLink = Regex("""youtube\.com/|youtu\.be/|instagram\.com/""", RegexOption.IGNORE_CASE)

internal fun isMovieLink(text: String) = movieLink.containsMatchIn(text)

internal fun changed(new: String?, old: String?) = new.takeUnless { it == old }
private fun changed(new: Int?, old: Int?) = if (new == old) null else new ?: 0

@Immutable
data class MovieEditor(
    val original: Movie? = null,
    val input: String = "",
    val fields: MovieRequest = MovieRequest(status = MovieStatus.Wanted, kind = MovieKind.Film),
    val genres: String = "", // as typed, so a trailing comma survives
    val poster: String? = null,
    val results: List<MovieHit> = emptyList(),
    val searching: Boolean = false,
    val resolving: Boolean = false,
    val hasLink: Boolean = false,
    val matched: Boolean = false,
    val onJellyfin: Boolean = false,
    val hint: String? = null,
) {
    /** The state right after typing or pasting [text]. */
    fun typed(text: String): MovieEditor {
        // Correcting a typed name keeps details entered by hand. Details of another title are dropped.
        val keep = !matched && !hasLink && !isMovieLink(text)
        val base = if (keep) this else MovieEditor(
            fields = MovieRequest(status = fields.status, kind = MovieKind.Film, watchedAt = fields.watchedAt, where = fields.where),
        )
        val link = isMovieLink(text)
        return base.copy(
            input = text, hasLink = link, resolving = link, searching = !link && text.trim().length >= 2,
            results = if (link || text.trim().length < 2) emptyList() else results, hint = null,
            fields = base.fields.copy(title = text.takeUnless { link }),
        )
    }

    /** The state right after choosing a search result, while its details load. */
    fun picked(hit: MovieHit): MovieEditor {
        // After a wrong match only what the user pasted or typed stays, not that other title's links.
        val base = if (!matched) fields else MovieRequest(
            status = fields.status, watchedAt = fields.watchedAt, where = fields.where, notes = fields.notes,
            trailerUrl = fields.trailerUrl.takeIf { videoLink.containsMatchIn(input) },
        )
        return copy(
            input = hit.title, resolving = true, searching = false, matched = false, results = emptyList(), hint = null,
            fields = base.copy(title = hit.title, year = hit.year, kind = hit.kind),
        )
    }

    /** Fill in a resolver answer. Links and notes that are already here win over suggested ones. */
    fun resolved(response: ResolveMovieResponse): MovieEditor {
        val s = response.suggestion
        return copy(
            resolving = false, searching = false, matched = response.matched, poster = response.poster,
            onJellyfin = response.onJellyfin, results = response.results,
            hint = response.warnings.firstOrNull() ?: response.overview,
            genres = s.genres.orEmpty().joinToString(", "),
            fields = s.copy(
                title = s.title ?: fields.title, year = s.year ?: fields.year, status = fields.status,
                kind = s.kind ?: MovieKind.Film, watchedAt = fields.watchedAt, where = fields.where,
                imdbUrl = fields.imdbUrl ?: s.imdbUrl, letterboxdUrl = fields.letterboxdUrl ?: s.letterboxdUrl,
                trailerUrl = fields.trailerUrl ?: s.trailerUrl, notes = fields.notes ?: s.notes,
            ),
        )
    }

    // Do not overwrite a partner's concurrent changes to fields we didn't touch.
    fun request(): MovieRequest {
        val names = genres.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val f = fields.copy(title = fields.title?.trim(), genres = names)
        val watched = f.status == MovieStatus.Watched
        val old = original ?: return f.copy(
            genres = names.ifEmpty { null }, watchedAt = f.watchedAt.takeIf { watched }, where = f.where.takeIf { watched },
        )
        return MovieRequest(
            title = changed(f.title, old.title),
            status = f.status.takeUnless { it == old.status },
            kind = f.kind.takeUnless { it == old.kind },
            year = changed(f.year, old.year),
            runtime = changed(f.runtime, old.runtime),
            genres = names.takeUnless { it == old.genres },
            director = changed(f.director, old.director),
            imdbUrl = changed(f.imdbUrl, old.imdbUrl),
            letterboxdUrl = changed(f.letterboxdUrl, old.letterboxdUrl),
            trailerUrl = changed(f.trailerUrl, old.trailerUrl),
            watchedAt = changed(f.watchedAt, old.watchedAt).takeIf { watched },
            where = changed(f.where, old.where).takeIf { watched },
            notes = changed(f.notes, old.notes),
        )
    }
}

internal fun movieOrder(sort: String): Comparator<Movie> {
    val pinned = compareByDescending<Movie> { it.pinned }
    return when (sort) {
        "title" -> pinned.thenBy { it.title.lowercase() }
        "rating" -> pinned.thenByDescending { ratingScore(it.ratingAyush, it.ratingAmrita) }
        "watched" -> pinned.thenByDescending { it.watchedAt.orEmpty() }
        "runtime" -> pinned.thenBy { it.runtime ?: Int.MAX_VALUE }
        else -> pinned
    }.thenByDescending { it.createdAt }.thenByDescending { it.id }
}

internal fun MoviesMeta.forMovies(rows: List<Movie>): MoviesMeta {
    val genres = rows.flatMap { it.genres }.groupingBy { it }.eachCount()
    val venues = rows.groupingBy { it.where }.eachCount()
    return copy(
        genres = genres.map { (name, count) -> PlaceCategory(name, name, count) }
            .sortedWith(compareByDescending<PlaceCategory> { it.count }.thenBy { it.id.lowercase() }),
        where = where.map { it.copy(count = venues[it.id] ?: 0) },
    )
}
