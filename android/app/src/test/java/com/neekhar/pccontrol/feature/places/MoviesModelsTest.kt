package com.neekhar.pccontrol.feature.places

import com.neekhar.pccontrol.core.network.PcApiClient
import java.time.ZoneOffset
import kotlin.random.Random
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MoviesModelsTest {
    private val json = PcApiClient.DefaultJson
    private val sample = """
        {
          "id": 3, "title": "Past Lives", "media_type": "movie", "status": "watched", "tmdb_id": 666277, "year": 2023,
          "runtime_min": 106, "genres": ["Drama", "Romance"], "director_or_creator": "Celine Song",
          "poster_url": "https://image.tmdb.org/t/p/w500/a.jpg", "poster": "/pc/api/movies/3/poster?v=a",
          "imdb_url": null, "letterboxd_url": null, "trailer_url": null, "where_watched": "projector",
          "where_watched_label": "Projector", "watched_at": "2026-12-12", "rating_ayush": 4, "rating_amrita": null,
          "rating_avg": null, "notes": null, "pinned": true, "board_x": null, "board_y": null, "added_by": "amrita",
          "added_by_name": "Amrita", "created_at": 1700000000, "updated_at": 1700000123,
          "moments": [
            {"id": 1, "kind": "scene", "text": "The bar", "timestamp_hint": "01:32:10", "added_by": "ayush",
             "added_by_name": "Ayush", "created_at": 1700000123},
            {"id": 2, "kind": "quote", "text": "See you then", "timestamp_hint": null, "added_by": "amrita",
             "added_by_name": "Amrita", "created_at": 1700000124}
          ],
          "comments": [{"id": 5, "body": "We cried", "added_by": "amrita", "added_by_name": "Amrita",
            "created_at": 1700000200}],
          "jellyfin_available": true, "seerr_status": "available"
        }
    """.trimIndent()

    private fun movie(id: Long, status: MovieStatus = MovieStatus.Wanted, runtime: Int? = 100, by: String = "ayush") = Movie(
        id = id, title = "Film $id", status = status, kind = MovieKind.Film, runtime = runtime, addedBy = by,
        addedByName = by, createdAt = 1, updatedAt = 1,
    )

    @Test
    fun listDecodes() {
        val response = json.decodeFromString<MoviesResponse>(
            """{"movies":[$sample],"meta":{"genres":[{"id":"Drama","label":"Drama","count":1}],
                "where_watched":[{"id":"projector","label":"Projector","count":1}],"seerr_online":true}}""",
        )
        val movie = response.movies.single()
        assertEquals("2023 · 1h 46m", movie.facts)
        assertEquals("See you then", movie.bestMoment?.text)
        assertEquals("01:32:10", movie.moments.first().timestamp)
        assertEquals("We cried", movie.comments.single().body)
        assertEquals("Projector", response.meta.where.single().label)
        assertEquals(Lattice.Poster, movie.lattice)
        assertTrue(movie.onJellyfin)
    }

    @Test
    fun ratingsAverageOnlyWhenBothHaveRated() {
        val movie = json.decodeFromString<Movie>(sample)
        val both = movie.withRating(amrita = true, stars = 5)
        assertEquals(4, both.ratingAyush)
        assertEquals(4.5, both.ratingAvg)
        assertNull(both.withRating(amrita = false, stars = null).ratingAvg)
    }

    @Test
    fun editsAreSparseAndClearsAreExplicit() {
        val movie = json.decodeFromString<Movie>(sample)
        val editor = MovieEditor(
            original = movie, genres = "Drama, Romance",
            fields = MovieRequest(title = movie.title, status = movie.status, kind = movie.kind, year = movie.year,
                runtime = movie.runtime, director = movie.director, watchedAt = movie.watchedAt, where = movie.where),
        )
        assertEquals(MovieRequest(), editor.request())
        val edited = editor.copy(genres = "Drama,", fields = editor.fields.copy(runtime = null, where = "", notes = "Again!"))
        assertEquals("""{"runtime_min":0,"genres":["Drama"],"where_watched":"","notes":"Again!"}""",
            json.encodeToString(edited.request()))
        val unwatched = editor.copy(fields = editor.fields.copy(status = MovieStatus.Wanted, where = "tv"))
        assertEquals("""{"status":"want_to_watch"}""", json.encodeToString(unwatched.request()))
        assertEquals("""{"rating":0}""", json.encodeToString(MovieRequest(rating = 0)))
    }

    @Test
    fun filtersNarrowTheBoard() {
        val movie = json.decodeFromString<Movie>(sample)
        val any = MoviesFilters(status = null)
        assertTrue(movie.matches(any.copy(genre = "drama", short = true, onJellyfin = true, addedBy = "amrita")))
        assertTrue(movie.matches(any.copy(query = "see you")))
        assertTrue(movie.matches(any.copy(query = "celine")))
        assertFalse(movie.matches(any.copy(kind = MovieKind.Show)))
        assertFalse(movie.matches(any.copy(addedBy = "ayush")))
        assertFalse(movie.copy(runtime = 120).matches(any.copy(short = true)))
        assertFalse(movie.copy(runtime = null).matches(any.copy(short = true)))
        assertEquals("watched", MoviesFilters(MovieStatus.Watched).sort)
    }

    @Test
    fun tonightComesFromTheFilteredWatchlistWithoutRepeating() {
        val movies = listOf(movie(1), movie(2, by = "amrita"), movie(3, MovieStatus.Watched), movie(4, runtime = 180))
        val short = MoviesFilters(short = true)
        repeat(20) { seed ->
            assertEquals(2L, movies.pickTonight(short, last = 1L, random = Random(seed))?.id)
        }
        assertEquals(2L, movies.pickTonight(short.copy(addedBy = "amrita"), last = 2L)?.id)
        // The Watched tab still picks from the watchlist.
        assertNotEquals(3L, movies.pickTonight(MoviesFilters(status = MovieStatus.Watched), last = null)?.id)
        assertNull(movies.pickTonight(MoviesFilters(onJellyfin = true), last = null))
    }

    @Test
    fun typingSearchesAndLinksResolve() {
        val typed = MovieEditor().typed("Past Li")
        assertTrue(typed.searching)
        assertEquals("Past Li", typed.fields.title)
        val pasted = typed.typed("https://boxd.it/abc")
        assertTrue(pasted.resolving && pasted.hasLink && !pasted.searching)
        assertNull(pasted.fields.title)
        assertFalse(MovieEditor().typed("P").searching)
        for (link in listOf("tt13238346", "imdb.com/title/tt13238346", "look https://youtu.be/x")) assertTrue(link, isMovieLink(link))
        for (title in listOf("Past Lives", "tt", "Letterboxd the film")) assertFalse(title, isMovieLink(title))
    }

    @Test
    fun aWrongMatchLeavesNothingBehindButThePastedVideo() {
        val video = "https://www.youtube.com/watch?v=x"
        val wrong = MovieEditor().typed(video).resolved(ResolveMovieResponse(
            matched = true,
            suggestion = MovieRequest(title = "Wrong", kind = MovieKind.Film, tmdbId = 1, director = "Nobody",
                imdbUrl = "https://www.imdb.com/title/tt1/", trailerUrl = video),
        ))
        val picked = wrong.picked(MovieHit(tmdbId = 2, kind = MovieKind.Show, title = "Right", year = 2020))
        assertEquals(MovieRequest(title = "Right", year = 2020, kind = MovieKind.Show, status = MovieStatus.Wanted,
            trailerUrl = video), picked.fields)
        val right = picked.resolved(ResolveMovieResponse(matched = true, suggestion = MovieRequest(title = "Right",
            kind = MovieKind.Show, tmdbId = 2, genres = listOf("Drama"), trailerUrl = "https://www.youtube.com/watch?v=y")))
        assertEquals(video, right.request().trailerUrl)
        assertEquals(2L, right.request().tmdbId)
        assertEquals(listOf("Drama"), right.request().genres)
    }

    @Test
    fun runtimesReadNaturally() {
        assertEquals(listOf(null, null, "45m", "2h", "1h 46m"), listOf(null, 0, 45, 120, 106).map(::runtimeText))
    }

    @Test
    fun commentAgesGetShorterThenBecomeDates() {
        val now = 1_798_545_600L // 2026-12-29 12:00 UTC
        fun age(seconds: Long) = commentAge(now - seconds, now, ZoneOffset.UTC)
        assertEquals("now", age(-5))
        assertEquals("12m", age(12 * 60))
        assertEquals("5h", age(5 * 3600))
        assertEquals("yesterday", age(20 * 3600))
        assertEquals("3d", age(3 * 86_400))
        assertEquals("19 DEC", age(10 * 86_400))
        assertEquals("29 DEC 2025", age(365 * 86_400))
    }

    @Test
    fun moviesNeverOverlapOnTheBoard() {
        val movies = (1L..60L).map { movie(it, if (it % 2 == 0L) MovieStatus.Watched else MovieStatus.Wanted) }
        val layout = boardLayout(movies)
        assertEquals(60, layout.size)
        for ((id, rect) in layout) for ((other, r) in layout) if (id != other) assertFalse("$id overlaps $other", rect.overlaps(r))
    }
}
