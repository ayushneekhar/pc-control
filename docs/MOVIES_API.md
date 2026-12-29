# PC Control `/pc/api/movies/*` contract (the Movies half of the scrapbook)

The sibling of [Places](PLACES_API.md): same auth, member access (`/api/movies*`), error shape, attribution, per-person
rating, comment, pin and board-position rules. Only the differences are listed here.

Storage: `~/.local/state/pc-control/movies.db` (chmod 600, WAL; `PCAPI_MOVIES_DB` overrides), tables `movies`,
`movie_moments`, `movie_comments`. Resized posters are cached beside it in `movies-posters/`.
Titles, posters and availability come from the local Seerr, so there is no extra TMDB key. With Seerr down, everything
except search, matching and requests keeps working.

## Movie object
```
{ id, title, media_type: "movie"|"tv", status: "want_to_watch"|"watched", tmdb_id, year, runtime_min, genres: [str],
  director_or_creator, poster_url (TMDB, as saved), poster ("/pc/api/movies/poster?path=…" or null; show this one),
  imdb_url, letterboxd_url, trailer_url (YouTube, Reel or any link),
  where_watched: "theatre"|"projector"|"watch_together"|"laptop"|"tv"|null, where_watched_label,
  watched_at ("YYYY-MM-DD"|null), rating_ayush, rating_amrita (1..5|null), rating_avg (both rated, else null), notes,
  pinned, board_x, board_y, added_by, added_by_name, created_at, updated_at (epoch seconds),
  moments: [Moment], comments: [Comment], jellyfin_available: bool, seerr_status: str|null }
Moment = { id, kind: "quote"|"scene"|"memory", text, timestamp_hint (free text, "01:12:40"|null), added_by, added_by_name, created_at }
Comment = { id, body, added_by, added_by_name, created_at }
```
`seerr_status` is `available`, `partial` (some seasons), `grabbing`, `requested` or another Seerr state, null when unknown.
`jellyfin_available` is true for `available` and `partial`. One bulk Seerr call covers all titles; it is cached for a
minute and refreshed in the background, so the list never waits on it.

## Endpoints
- `GET /pc/api/movies?status=&media_type=&genre=&added_by=&where_watched=&q=&sort=recent|rating|watched|title|runtime` →
  `{ movies: [Movie], meta: { genres, where_watched, media_types: [{id,label,count}], people, counts, seerr_online } }`.
  Pinned titles come first in every sort. `q` also searches moments and comments.
- `POST /pc/api/movies` (any writable field; only `title` is required) → 201 `{ ok, duplicate: false, movie }`.
  The same title already saved (same TMDB id, or same name, type and year) → 200 `{ duplicate: true, movie }`, unchanged.
- `GET /pc/api/movies/<id>` → `{ movie }`.
- `PATCH /pc/api/movies/<id>` → `{ ok, movie }`; 409 when it would become a duplicate. `null`, `""` or `0` clears a field.
  `rating` is always the caller's own. Becoming `watched` stamps today unless a date is sent; going back to
  `want_to_watch` clears the date and the venue.
- `DELETE /pc/api/movies/<id>` → `{ ok, deleted }`.
- `POST /pc/api/movies/<id>/moments` `{ kind, text, timestamp_hint? }` → 201 `{ ok, moment, movie }`;
  `DELETE …/moments/<moment_id>` → `{ ok, deleted, movie }` (either person).
- `POST /pc/api/movies/<id>/comments` `{ body }` → 201 `{ ok, comment, movie }`;
  `DELETE …/comments/<comment_id>` → `{ ok, deleted, movie }` (the author or an admin).
- `POST /pc/api/movies/<id>/request-seerr` → `{ ok, already, movie }`. This starts a real download. 400 without a `tmdb_id`.
- `GET /pc/api/movies/search?q=` → `{ results: [Hit], warnings }`, with
  `Hit = { tmdb_id, media_type, title, year, overview, poster_url, poster, seerr_status, jellyfin_available, movie_id }`.
  `movie_id` is set when that title is already saved.
- `POST /pc/api/movies/resolve` `{ tmdb_id, media_type }` or `{ url }` (an IMDb, TMDB, Letterboxd, YouTube or Instagram
  link, share text around one, or a plain title) →
  `{ ok, source, url, matched, suggestion: {writable fields}, poster, overview, seerr_status, jellyfin_available, results: [Hit], warnings }`.
  Only an exact title match is filled in (`matched: true`). Otherwise `results` holds the likeliest titles to choose from.
  Links are fetched under the same [safety rules](PLACES_API.md#resolver-safety) as Places.
- `GET /pc/api/movies/poster?path=` → image bytes from TMDB only, cached on disk and immutable to clients.
