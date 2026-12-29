"""Shared Movies scrapbook for Ayush & Amrita: `/pc/api/movies/*`, the sibling of `places.py`.

One SQLite file (`~/.local/state/pc-control/movies.db`, chmod 600, WAL, `PCAPI_MOVIES_DB` overrides). Identity,
per-person ratings, board positions and comments follow the same rules as Places (`places.SharedLogbook`).

Metadata comes from the local Seerr (TMDB search + details), so there is no extra API key. Seerr also knows what is
on Jellyfin: one bulk call covers every title, is cached for a minute, and is refreshed in the background so the
list never waits on it. When Seerr is down everything still works with hand-typed details.

`POST /pc/api/movies/resolve` accepts a picked TMDB id, a pasted IMDb / TMDB / Letterboxd / YouTube / Instagram link
(or share text around one), or a plain title. Pages are fetched with the SSRF-safe `places.SafeFetcher`. A link that
names a title we can't match exactly comes back with candidates instead of a guess.

Posters are only ever TMDB files. They are served through `GET /pc/api/movies/poster` with a small disk cache, so
they also load on networks that block image.tmdb.org.
"""

from __future__ import annotations

import hashlib
import json
import os
import re
import sqlite3
import threading
import time
import unicodedata
import urllib.parse
from concurrent.futures import Future
from typing import Any, Callable

import places as _p
from places import PEOPLE, PlacesError

STATUSES = ("want_to_watch", "watched")
MEDIA_TYPES: tuple[tuple[str, str], ...] = (("movie", "Movie"), ("tv", "TV"))
WHERE_WATCHED: tuple[tuple[str, str], ...] = (
    ("theatre", "Theatre"),
    ("projector", "Projector"),
    ("watch_together", "Watch Together"),
    ("laptop", "Laptop"),
    ("tv", "TV"),
)
MOMENT_KINDS = ("quote", "scene", "memory")
SORTS = ("recent", "rating", "watched", "title", "runtime")
MEDIA_TYPE_IDS = tuple(k for k, _ in MEDIA_TYPES)
WHERE_IDS = tuple(k for k, _ in WHERE_WATCHED)
WHERE_LABELS = dict(WHERE_WATCHED)

MAX_TITLE = 160
MAX_PERSON = 160
MAX_GENRES = 10
MAX_GENRE = 40
MAX_MOMENT = 1000
MAX_MOMENTS = 200
MAX_TIMESTAMP = 40

DEFAULT_DB_PATH = os.path.join(os.path.expanduser("~"), ".local", "state", "pc-control", "movies.db")


def default_db_path() -> str:
    return (os.environ.get("PCAPI_MOVIES_DB") or "").strip() or DEFAULT_DB_PATH


# ---------------------------------------------------------------- store

SCHEMA = """
CREATE TABLE IF NOT EXISTS movies (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  title TEXT NOT NULL,
  media_type TEXT NOT NULL DEFAULT 'movie' CHECK (media_type IN ('movie','tv')),
  status TEXT NOT NULL DEFAULT 'want_to_watch' CHECK (status IN ('want_to_watch','watched')),
  tmdb_id INTEGER,
  year INTEGER,
  runtime_min INTEGER,
  genres TEXT NOT NULL DEFAULT '[]',
  director_or_creator TEXT,
  poster_url TEXT,
  imdb_url TEXT,
  letterboxd_url TEXT,
  trailer_url TEXT,
  where_watched TEXT,
  watched_at TEXT,
  rating_ayush INTEGER CHECK (rating_ayush IS NULL OR rating_ayush BETWEEN 1 AND 5),
  rating_amrita INTEGER CHECK (rating_amrita IS NULL OR rating_amrita BETWEEN 1 AND 5),
  notes TEXT,
  pinned INTEGER NOT NULL DEFAULT 0,
  board_x REAL,
  board_y REAL,
  added_by TEXT NOT NULL CHECK (added_by IN ('ayush','amrita')),
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_movies_latest
  ON movies(status, COALESCE(watched_at, '') DESC, updated_at DESC, id DESC);
CREATE UNIQUE INDEX IF NOT EXISTS idx_movies_tmdb ON movies(tmdb_id, media_type) WHERE tmdb_id IS NOT NULL;
CREATE TABLE IF NOT EXISTS movie_moments (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  movie_id INTEGER NOT NULL REFERENCES movies(id) ON DELETE CASCADE,
  kind TEXT NOT NULL CHECK (kind IN ('quote','scene','memory')),
  text TEXT NOT NULL,
  timestamp_hint TEXT,
  added_by TEXT NOT NULL CHECK (added_by IN ('ayush','amrita')),
  created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_movie_moments_movie ON movie_moments(movie_id, id);
CREATE TABLE IF NOT EXISTS movie_comments (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  movie_id INTEGER NOT NULL REFERENCES movies(id) ON DELETE CASCADE,
  body TEXT NOT NULL,
  added_by TEXT NOT NULL CHECK (added_by IN ('ayush','amrita')),
  created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_movie_comments_movie ON movie_comments(movie_id, id);
"""

MOVIE_COLUMNS = (
    "title", "media_type", "status", "tmdb_id", "year", "runtime_min", "genres", "director_or_creator", "poster_url",
    "imdb_url", "letterboxd_url", "trailer_url", "where_watched", "watched_at", "rating_ayush", "rating_amrita",
    "notes", "pinned", "board_x", "board_y", "added_by",
)


def title_key(title: Any) -> str:
    """Case, accent, spacing and punctuation-insensitive form ("K.G.F: Chapter 2" == "KGF Chapter 2")."""
    s = unicodedata.normalize("NFKD", str(title or "")).casefold().replace("&", "and")
    return "".join(ch for ch in s if unicodedata.category(ch)[0] in "LN" or unicodedata.category(ch) == "Mc")


class MoviesStore(_p.LogbookStore):
    SCHEMA = SCHEMA
    TABLE = "movies"
    ENTRY = "movie"
    CHILDREN = (("moments", "id"), ("comments", "id"))

    def __init__(self, db_path: str | None = None, clock: Callable[[], float] = time.time) -> None:
        super().__init__(db_path or default_db_path(), clock)

    @property
    def posters_dir(self) -> str:
        return os.path.join(os.path.dirname(os.path.abspath(self.path)), "movies-posters")

    def get(self, movie_id: int) -> dict[str, Any] | None:
        return next(iter(self._entries(movie_id)), None)

    def saved_titles(self) -> dict[tuple[str, int], int]:
        with self._lock:
            return {(r["media_type"], r["tmdb_id"]): r["id"] for r in self._conn.execute(
                "SELECT media_type, tmdb_id, id FROM movies WHERE tmdb_id IS NOT NULL")}

    @staticmethod
    def _duplicate(conn: sqlite3.Connection, f: dict[str, Any], exclude: int = 0) -> int | None:
        """The entry for the same title: same TMDB id, or same normalized title + year when either has no id."""
        tmdb_id = f.get("tmdb_id")
        key = title_key(f["title"])
        rows = conn.execute(
            "SELECT id, title, tmdb_id, year FROM movies WHERE media_type=? AND id<>? ORDER BY id",
            (f["media_type"], exclude),
        ).fetchall()
        for r in rows:
            if tmdb_id and r["tmdb_id"]:
                if r["tmdb_id"] == tmdb_id:
                    return int(r["id"])
            elif key and r["year"] == f.get("year") and title_key(r["title"]) == key:
                return int(r["id"])
        return None

    def create(self, fields: dict[str, Any]) -> tuple[dict[str, Any], bool]:
        """(row, created). A double tap returns the row that is already there."""
        now = self._now()
        cols = [c for c in MOVIE_COLUMNS if c in fields]
        with self.tx() as c:
            mid = self._duplicate(c, fields)
            created = mid is None
            if mid is None:
                cur = c.execute(
                    f"INSERT INTO movies ({', '.join(cols)}, created_at, updated_at) "
                    f"VALUES ({', '.join('?' * len(cols))}, ?, ?)",
                    [fields[k] for k in cols] + [now, now],
                )
                mid = int(cur.lastrowid)
        return self.get(mid) or {}, created

    def update(self, movie_id: int, fields: dict[str, Any]) -> dict[str, Any] | None:
        cols = [c for c in MOVIE_COLUMNS if c in fields]
        with self.tx() as c:
            row = c.execute("SELECT * FROM movies WHERE id=?", (movie_id,)).fetchone()
            if row is None:
                return None
            if any(k in fields for k in ("title", "year", "tmdb_id", "media_type")):
                if self._duplicate(c, {**dict(row), **fields}, exclude=movie_id) is not None:
                    raise PlacesError(409, "That title is already in your scrapbook")
            sets = [f"{k}=?" for k in cols]
            vals: list[Any] = [fields[k] for k in cols]
            if not cols or any(k not in _p.BOARD_COLUMNS for k in cols):
                sets.append("updated_at=?")
                vals.append(self._now())
            c.execute(f"UPDATE movies SET {', '.join(sets)} WHERE id=?", vals + [movie_id])
        return self.get(movie_id)

    def delete(self, movie_id: int) -> bool:
        with self.tx() as c:
            return bool(c.execute("DELETE FROM movies WHERE id=?", (movie_id,)).rowcount)

    def add_moment(self, movie_id: int, fields: dict[str, Any]) -> dict[str, Any] | None:
        return self._add_child("movie_moments", movie_id, fields, MAX_MOMENTS, "moments")

    def delete_moment(self, movie_id: int, moment_id: int) -> bool:
        return self._delete_child("movie_moments", movie_id, moment_id)


# ---------------------------------------------------------------- field validation


def _clean_int(raw: Any, field: str, low: int, high: int) -> int | None:
    """An integer in range; null, "" and 0 all clear it."""
    if raw is None or raw == "" or (raw == 0 and not isinstance(raw, bool)):
        return None
    try:
        if isinstance(raw, bool):
            raise ValueError
        f = float(raw)
        if not f.is_integer() or not low <= f <= high:
            raise ValueError
    except (TypeError, ValueError, OverflowError):
        raise PlacesError(400, f"{field} must be a whole number between {low} and {high}, or null") from None
    return int(f)


def _clean_genres(raw: Any) -> str:
    if raw is None:
        return "[]"
    if not isinstance(raw, list):
        raise PlacesError(400, "genres must be a list of names")
    out: dict[str, str] = {}
    for g in raw:
        name = _p._clean_str(g, "genre", MAX_GENRE)
        if name:
            out.setdefault(name.casefold(), name)
    if len(out) > MAX_GENRES:
        raise PlacesError(400, f"at most {MAX_GENRES} genres")
    return json.dumps(list(out.values()), ensure_ascii=False)


# ---------------------------------------------------------------- posters

POSTER_HOST = "image.tmdb.org"
POSTER_SIZES = ("w154", "w342", "w500", "w780")
DEFAULT_POSTER_SIZE = "w500"
POSTER_CACHE_FILES = 1500
_POSTER_FILE_RE = re.compile(r"/([A-Za-z0-9_-]{4,80}\.(?:jpg|jpeg|png|webp))", re.IGNORECASE)
_POSTER_URL_PATH_RE = re.compile(r"/t/p/[a-z0-9_]{2,20}(/[^/]+)")


def poster_path(raw: Any) -> str | None:
    """`https://image.tmdb.org/t/p/w300/abc.jpg` or `/abc.jpg` → `/abc.jpg`; anything else → None."""
    s = str(raw or "").strip()
    if not s.startswith("/"):
        try:
            u = urllib.parse.urlsplit(s)
            host = u.hostname
        except ValueError:
            return None
        m = _POSTER_URL_PATH_RE.fullmatch(u.path)
        if u.scheme != "https" or host != POSTER_HOST or not m:
            return None
        s = m.group(1)
    return s if _POSTER_FILE_RE.fullmatch(s) else None


def poster_url(raw: Any, size: str = DEFAULT_POSTER_SIZE) -> str | None:
    path = poster_path(raw)
    return f"https://{POSTER_HOST}/t/p/{size}{path}" if path else None


def poster_proxy_url(raw: Any, size: str = DEFAULT_POSTER_SIZE) -> str | None:
    path = poster_path(raw)
    if not path:
        return None
    url = f"/pc/api/movies/poster?path={urllib.parse.quote(path, safe='')}"
    return url if size == DEFAULT_POSTER_SIZE else f"{url}&size={size}"


# ---------------------------------------------------------------- presentation


def present_moment(row: dict[str, Any]) -> dict[str, Any]:
    who = str(row.get("added_by") or "ayush")
    return {
        "id": int(row["id"]),
        "kind": row["kind"],
        "text": row["text"],
        "timestamp_hint": row.get("timestamp_hint"),
        "added_by": who,
        "added_by_name": PEOPLE.get(who, who.title()),
        "created_at": int(row.get("created_at") or 0),
    }


def _genres(row: dict[str, Any]) -> list[str]:
    try:
        val = json.loads(row.get("genres") or "[]")
    except ValueError:
        return []
    return [str(g) for g in val] if isinstance(val, list) else []


def on_jellyfin(status: str | None) -> bool:
    return status in ("available", "partial")


def present_movie(row: dict[str, Any], seerr_status: str | None = None) -> dict[str, Any]:
    who = str(row.get("added_by") or "ayush")
    ra, rb = row.get("rating_ayush"), row.get("rating_amrita")
    where = row.get("where_watched")
    return {
        "id": int(row["id"]),
        "title": row["title"],
        "media_type": row["media_type"],
        "status": row["status"],
        "tmdb_id": row.get("tmdb_id"),
        "year": row.get("year"),
        "runtime_min": row.get("runtime_min"),
        "genres": _genres(row),
        "director_or_creator": row.get("director_or_creator"),
        "poster_url": row.get("poster_url"),
        "poster": poster_proxy_url(row.get("poster_url")),
        "imdb_url": row.get("imdb_url"),
        "letterboxd_url": row.get("letterboxd_url"),
        "trailer_url": row.get("trailer_url"),
        "where_watched": where,
        "where_watched_label": WHERE_LABELS.get(where) if where else None,
        "watched_at": row.get("watched_at"),
        "rating_ayush": ra,
        "rating_amrita": rb,
        "rating_avg": _p._rating_avg(ra, rb),
        "notes": row.get("notes"),
        "pinned": bool(row.get("pinned")),
        "board_x": row.get("board_x"),
        "board_y": row.get("board_y"),
        "added_by": who,
        "added_by_name": PEOPLE.get(who, who.title()),
        "created_at": int(row.get("created_at") or 0),
        "updated_at": int(row.get("updated_at") or 0),
        "moments": [present_moment(m) for m in row.get("moments") or []],
        "comments": [_p.present_comment(c) for c in row.get("comments") or []],
        "jellyfin_available": on_jellyfin(seerr_status),
        "seerr_status": seerr_status,
    }


# ---------------------------------------------------------------- Seerr status cache


class SeerrStatuses:
    """`{(media_type, tmdb_id): status}` for every title Seerr tracks, from one local call.

    Only the very first read waits (briefly). Later reads return what is cached and refresh it in the background.
    While Seerr is unreachable the last known statuses stay; before the first success `get` answers None.
    """

    TTL_SEC = 60.0
    TIMEOUT_SEC = 2.0

    def __init__(self, seerr_fn: Callable[[], Any], clock: Callable[[], float] = time.monotonic) -> None:
        self._seerr_fn = seerr_fn
        self._clock = clock
        self._lock = threading.Lock()
        self._map: dict[tuple[str, int], str] | None = None
        self._next = float("-inf")
        self._busy = False

    def _refresh(self) -> None:
        fresh = None
        try:
            seerr = self._seerr_fn()
            if seerr is not None:
                fresh = dict(seerr.media_statuses(timeout=self.TIMEOUT_SEC))
        except Exception:
            pass  # offline: keep what we have and try again after the TTL
        with self._lock:
            if fresh is not None:
                self._map = fresh
            self._next = self._clock() + self.TTL_SEC
            self._busy = False

    def snapshot(self) -> dict[tuple[str, int], str] | None:
        with self._lock:
            due = not self._busy and self._clock() >= self._next
            if due:
                self._busy = True
            cached = self._map
        if due and cached is None:
            self._refresh()
            with self._lock:
                return self._map
        if due:
            threading.Thread(target=self._refresh, name="movies-seerr-status", daemon=True).start()
        return cached

    def of(self, row: dict[str, Any], snapshot: dict[tuple[str, int], str] | None) -> str | None:
        if snapshot is None or not row.get("tmdb_id"):
            return None
        return snapshot.get((row["media_type"], int(row["tmdb_id"])), "none")

    def note(self, media_type: str, tmdb_id: int, status: str) -> None:
        """Record what we just learned (details lookup, new request) without waiting for the next refresh."""
        with self._lock:
            if self._map is not None:
                self._map = {**self._map, (media_type, int(tmdb_id)): status}


# ---------------------------------------------------------------- link and title parsing

_IMDB_ID_RE = re.compile(r"\btt\d{6,10}\b")
_YT_ID_RE = re.compile(r"[A-Za-z0-9_-]{11}")
_BARE_LINK_RE = re.compile(
    r"(?<![\w/.@-])((?:www\.|m\.)?(?:imdb\.com|letterboxd\.com|boxd\.it|themoviedb\.org|youtube\.com|youtu\.be|"
    r"instagram\.com)/[^\s<>\"'`]+)", re.IGNORECASE,
)
_SPLIT_RE = re.compile(r"[|•·()\[\]\n\"“”]|\s[-–—]\s|\s?[–—]\s?|(?<=\w): (?=official\b)", re.IGNORECASE)
_NOISE_RE = re.compile(
    r"\b(?:the\s+)?(?:official|final|new|first|red\s+band|exclusive|extended)?\s*"
    r"(?:teaser\s+trailer|trailer|teaser|first\s+look|sneak\s+peek|movie\s+clip|clip|promo)s?\s*(?:#?\d+)?\b"
    r"|\bofficial\b|\b(?:4k|uhd|hd|imax|1080p)\b|\bseason\s+\d+\b|#\w+",
    re.IGNORECASE,
)
_EMOJI_LINE_RE = re.compile(r"[🎬🎥🎞📽🍿🎦📺]\ufe0f?\s*[:\-–]?\s*([^\n#|•🎬🎥🎞📽🍿🎦📺]+)")
_QUOTED_RE = re.compile(r"[\"“‘]([^\"“”’\n]{2,80})[\"”’]")
_TITLE_YEAR_RE = re.compile(r"([^\n\"“”()\[\]|#.!?]{2,80}?)\s*[(\[]((?:19|20)\d{2})[)\]]")
_YEAR_RE = re.compile(r"[(\[]((?:19|20)\d{2})(?:[-–][^)\]]*)?[)\]]")
_SITE_TITLES = {"imdb", "letterboxd", "youtube", "instagram", "themoviedb", "tmdb"}


def link_source(url: str) -> str:
    try:
        u = urllib.parse.urlsplit(url)
        host = (u.hostname or "").lower()
    except ValueError:
        return "web"
    host = re.sub(r"^(?:www|m|music)\.", "", host)
    if host == "imdb.com" and _IMDB_ID_RE.search(u.path):
        return "imdb"
    if host == "themoviedb.org" and re.match(r"/(?:movie|tv)/\d+", u.path):
        return "tmdb"
    if host == "boxd.it" or (host == "letterboxd.com" and "/film/" in u.path):
        return "letterboxd"
    if host in ("youtube.com", "youtu.be"):
        return "youtube"
    if _p._is_instagram_host((u.hostname or "").lower()):
        return "instagram"
    return "web"


def extract_link(text: str) -> tuple[str | None, list[str]]:
    """(best link, remaining lines of share text); a movie link beats any other link in the text."""
    url, rest = _p.extract_url(text)
    links = [_p._strip_trailing(m.group(0)) for m in _p._URL_IN_TEXT_RE.finditer(text[:8000])]
    known = next((u for u in links if link_source(u) != "web"), None)
    if known is None and url is None:
        m = _BARE_LINK_RE.search(text[:8000])
        if m:
            known = "https://" + _p._strip_trailing(m.group(1))
            rest = [ln for ln in (part.strip() for part in text[:8000].replace(m.group(1), " ").splitlines()) if ln]
    return known or url, rest


def youtube_id(url: str) -> str | None:
    u = urllib.parse.urlsplit(url)
    segs = [s for s in u.path.split("/") if s]
    vid = (urllib.parse.parse_qs(u.query).get("v") or [""])[0]
    if not vid and segs:
        vid = segs[0] if (u.hostname or "").lower().endswith("youtu.be") else segs[-1]
    return vid if _YT_ID_RE.fullmatch(vid) else None


def title_candidates(text: str | None) -> list[str]:
    """Likely titles in a page or video title, best first: "DUNE: PART TWO | Official Trailer" → ["DUNE: PART TWO"]."""
    out: dict[str, str] = {}
    for part in _SPLIT_RE.split(text or ""):
        name = re.sub(r"\s+", " ", _NOISE_RE.sub(" ", part)).strip(" .,:;!-–—'’")
        key = title_key(name)
        if key and key not in _SITE_TITLES and not re.fullmatch(r"(?:19|20)\d{2}", key) and len(name) <= MAX_TITLE:
            out.setdefault(key, name)
    return list(out.values())


def caption_candidates(caption: str | None) -> list[str]:
    """Likely titles in an Instagram caption: a 🎬 line, "Title (2023)", or something in quotes."""
    text = caption or ""
    found = [m.group(1) for m in _EMOJI_LINE_RE.finditer(text)]
    found += [m.group(1) for m in _TITLE_YEAR_RE.finditer(text)]
    found += [m.group(1) for m in _QUOTED_RE.finditer(text)]
    out: dict[str, str] = {}
    for raw in found:
        for name in title_candidates(raw)[:1]:
            out.setdefault(title_key(name), name)
    return list(out.values())


def _year_in(text: str | None) -> int | None:
    m = _YEAR_RE.search(text or "")
    return int(m.group(1)) if m else None


# ---------------------------------------------------------------- service

_ENTRY_RE = re.compile(r"/api/movies/(\d{1,19})")
_CHILDREN_RE = re.compile(r"/api/movies/(\d{1,19})/(moments|comments)")
_CHILD_RE = re.compile(r"/api/movies/(\d{1,19})/(moments|comments)/(\d{1,19})")
_REQUEST_RE = re.compile(r"/api/movies/(\d{1,19})/request-seerr")
POSTER_PATH = "/api/movies/poster"
_WRONG_METHOD = (405, {"error": "method not allowed"})
SEERR_DOWN = "Couldn't reach the movie database. Type the details in yourself."


def is_movies_path(path: str) -> bool:
    return path == "/api/movies" or path.startswith("/api/movies/")


def _id(raw: str) -> int:
    v = int(raw)
    if not 0 < v <= 2**62:
        raise PlacesError(404, "movie not found")
    return v


class MoviesService(_p.SharedLogbook):
    NOUN = "movie"

    def __init__(
        self,
        store: MoviesStore | None = None,
        fetcher: _p.SafeFetcher | None = None,
        clock: Callable[[], float] = time.time,
        principal_fn: Callable[[], Any] | None = None,
        seerr_fn: Callable[[], Any] = lambda: None,
    ) -> None:
        self._store = store
        self._store_lock = threading.Lock()
        self.fetcher = fetcher or _p.SafeFetcher()
        self.clock = clock
        self._principal_fn = principal_fn or (
            _p._auth_users_mod.get_current_principal if _p._auth_users_mod is not None else (lambda: None)
        )
        self._seerr_fn = seerr_fn
        self.statuses = SeerrStatuses(seerr_fn)
        self._poster_lock = threading.Lock()
        self._pending_posters: dict[str, Future] = {}

    @property
    def store(self) -> MoviesStore:  # type: ignore[override]
        if self._store is None:
            with self._store_lock:
                if self._store is None:
                    self._store = MoviesStore(clock=self.clock)
        return self._store

    def _present(self, row: dict[str, Any]) -> dict[str, Any]:
        return present_movie(row, self.statuses.of(row, self.statuses.snapshot()))

    # ------------------------------------------------------------ routing

    def route(self, method: str, path: str, body: dict[str, Any] | None, qs: dict[str, list[str]] | None):
        """Return (status, payload) for `/api/movies*` paths, else None."""
        if not is_movies_path(path):
            return None
        m = "GET" if method.upper() == "HEAD" else method.upper()
        b = body if isinstance(body, dict) else {}
        q = qs or {}
        try:
            return self._dispatch(m, path, b, q)
        except PlacesError as e:
            return e.status, {"error": e.message}
        except sqlite3.Error as e:
            return 500, {"error": f"movies database error: {type(e).__name__}"}

    def _dispatch(self, m: str, path: str, b: dict[str, Any], q: dict[str, list[str]]):
        if path == "/api/movies":
            if m == "GET":
                return self.list_movies(q)
            return self.create_movie(b) if m == "POST" else _WRONG_METHOD
        if path == "/api/movies/resolve":
            return self.resolve(b) if m == "POST" else _WRONG_METHOD
        if path == "/api/movies/search":
            return self.search(str((q.get("q") or [""])[0])) if m == "GET" else _WRONG_METHOD
        if path == POSTER_PATH:
            return (406, {"error": "poster bytes are served by the HTTP layer"}) if m == "GET" else _WRONG_METHOD
        mt = _REQUEST_RE.fullmatch(path)
        if mt:
            return self.request_seerr(_id(mt.group(1))) if m == "POST" else _WRONG_METHOD
        mt = _CHILDREN_RE.fullmatch(path)
        if mt:
            add = self.add_moment if mt.group(2) == "moments" else self.add_comment
            return add(_id(mt.group(1)), b) if m == "POST" else _WRONG_METHOD
        mt = _CHILD_RE.fullmatch(path)
        if mt:
            delete = self.delete_moment if mt.group(2) == "moments" else self.delete_comment
            return delete(_id(mt.group(1)), _id(mt.group(3))) if m == "DELETE" else _WRONG_METHOD
        mt = _ENTRY_RE.fullmatch(path)
        if mt:
            mid = _id(mt.group(1))
            if m == "GET":
                return self.get_movie(mid)
            if m == "PATCH":
                return self.update_movie(mid, b)
            return self.delete_movie(mid) if m == "DELETE" else _WRONG_METHOD
        return 404, {"error": "not found"}

    # ------------------------------------------------------------ list / read

    def list_movies(self, qs: dict[str, list[str]]):
        def choice(key: str, options: tuple[str, ...]) -> str:
            v = str((qs.get(key) or [""])[0] or "").strip().lower()
            if v in ("", "all"):
                return ""
            if v not in options:
                raise PlacesError(400, f"{key} must be one of: all, {', '.join(options)}")
            return v

        want = {
            "status": choice("status", STATUSES),
            "media_type": choice("media_type", MEDIA_TYPE_IDS),
            "added_by": choice("added_by", tuple(PEOPLE)),
            "where_watched": choice("where_watched", WHERE_IDS),
        }
        genre = str((qs.get("genre") or [""])[0]).strip().casefold()
        query = str((qs.get("q") or [""])[0]).strip().lower()[:120]
        sort = choice("sort", SORTS) or "recent"

        snap = self.statuses.snapshot()
        everything = [present_movie(r, self.statuses.of(r, snap)) for r in self.store.list_all()]

        def matches_search(p: dict[str, Any]) -> bool:
            hay = [p["title"], p["director_or_creator"] or "", p["notes"] or "", str(p["year"] or ""), *p["genres"],
                   *(x["text"] for x in p["moments"]), *(x["body"] for x in p["comments"])]
            return query in " ".join(hay).lower()

        candidates = [p for p in everything if matches_search(p)] if query else everything

        by_genre_candidates = candidates
        if genre:
            candidates = [p for p in candidates if genre in (g.casefold() for g in p["genres"])]
        movies = _p._matching(candidates, want)
        movies.sort(key=lambda p: (p["created_at"], p["id"]), reverse=True)
        if sort == "title":
            movies.sort(key=lambda p: p["title"].casefold())
        elif sort == "rating":
            movies.sort(key=lambda p: -_p._sort_score(p))
        elif sort == "watched":
            movies.sort(key=lambda p: p["watched_at"] or "", reverse=True)
        elif sort == "runtime":
            movies.sort(key=lambda p: p["runtime_min"] or 10**6)
        movies.sort(key=lambda p: not p["pinned"])

        def facet(key: str, options: tuple[tuple[str, str], ...]) -> list[dict[str, Any]]:
            return _p._facet(_p._matching(candidates, want, key) if want[key] else movies, key, options)

        by_genre: dict[str, int] = {}
        for p in _p._matching(by_genre_candidates, want) if genre else movies:
            for g in p["genres"]:
                by_genre[g] = by_genre.get(g, 0) + 1
        by_status = _p._matching(candidates, want, "status") if want["status"] else movies
        by_person = _p._matching(candidates, want, "added_by") if want["added_by"] else movies
        meta = {
            "genres": [{"id": g, "label": g, "count": n}
                       for g, n in sorted(by_genre.items(), key=lambda e: (-e[1], e[0].casefold()))],
            "where_watched": facet("where_watched", WHERE_WATCHED),
            "media_types": facet("media_type", MEDIA_TYPES),
            "people": [{"id": k, "name": v} for k, v in PEOPLE.items()],
            "counts": {
                "all": len(by_status),
                "want_to_watch": sum(p["status"] == "want_to_watch" for p in by_status),
                "watched": sum(p["status"] == "watched" for p in by_status),
                "ayush": sum(p["added_by"] == "ayush" for p in by_person),
                "amrita": sum(p["added_by"] == "amrita" for p in by_person),
                "total": len(everything),
                "pinned": sum(p["pinned"] for p in everything),
                "on_jellyfin": sum(p["jellyfin_available"] for p in everything),
            },
            "seerr_online": snap is not None,
        }
        return 200, {"movies": movies, "meta": meta}

    def get_movie(self, movie_id: int):
        entry = self._entry(movie_id)
        if entry is None:
            raise PlacesError(404, "movie not found")
        return 200, {"movie": entry}

    # ------------------------------------------------------------ writes

    def _movie_fields(self, b: dict[str, Any], current: dict[str, Any] | None, actor: str, is_admin: bool) -> dict[str, Any]:
        f: dict[str, Any] = {}
        creating = current is None
        if creating or "title" in b:
            f["title"] = _p._clean_str(b.get("title"), "title", MAX_TITLE, required=True)
        if creating or "media_type" in b:
            f["media_type"] = _p._clean_choice(b.get("media_type") or ("movie" if creating else None),
                                               "media_type", MEDIA_TYPE_IDS)
        if creating or "status" in b:
            f["status"] = _p._clean_choice(b.get("status") or ("want_to_watch" if creating else None), "status", STATUSES)
        for key, low, high in (("tmdb_id", 1, 2**31), ("year", 1870, 2100), ("runtime_min", 1, 6000)):
            if key in b:
                f[key] = _clean_int(b.get(key), key, low, high)
        if "genres" in b:
            f["genres"] = _clean_genres(b.get("genres"))
        if "director_or_creator" in b:
            f["director_or_creator"] = _p._clean_str(b.get("director_or_creator"), "director_or_creator", MAX_PERSON)
        if "poster_url" in b:
            f["poster_url"] = poster_url(b.get("poster_url"))
            if b.get("poster_url") and f["poster_url"] is None:
                raise PlacesError(400, "poster_url must be a TMDB poster")
        for key in ("imdb_url", "letterboxd_url", "trailer_url"):
            if key in b:
                f[key] = _p._clean_url(b.get(key), key)
        if "notes" in b:
            f["notes"] = _p._clean_str(b.get("notes"), "notes", _p.MAX_NOTES, multiline=True)
        if "pinned" in b:
            f["pinned"] = int(_p._clean_bool(b.get("pinned"), "pinned"))
        f.update(self._board_fields(b))
        f.update(self._added_by_field(b, current, actor, is_admin))
        f.update(self._rating_fields(b, current, actor, is_admin))
        if "where_watched" in b:
            f["where_watched"] = _p._clean_choice(b.get("where_watched"), "where_watched", WHERE_IDS, allow_null=True)
        if "watched_at" in b:
            f["watched_at"] = _p._clean_date(b.get("watched_at"), "watched_at")
        # Becoming watched stamps today unless a date was given; an unwatched title has no date or venue.
        old_status = (current or {}).get("status")
        if (f.get("status") or old_status) == "watched":
            if old_status != "watched" and not f.get("watched_at"):
                f["watched_at"] = _p._today(self.clock)
        elif creating or f.keys() & {"status", "watched_at", "where_watched"}:
            f["watched_at"] = f["where_watched"] = None
        return f

    def create_movie(self, b: dict[str, Any]):
        actor, is_admin = self._actor()
        row, created = self.store.create(self._movie_fields(b, None, actor, is_admin))
        return (201 if created else 200), {"ok": True, "duplicate": not created, "movie": self._present(row)}

    def update_movie(self, movie_id: int, b: dict[str, Any]):
        actor, is_admin = self._actor()
        current = self.store.parent(movie_id)
        row = self.store.update(movie_id, self._movie_fields(b, current, actor, is_admin)) if current else None
        if row is None:
            raise PlacesError(404, "movie not found")
        return 200, {"ok": True, "movie": self._present(row)}

    def delete_movie(self, movie_id: int):
        self._actor()
        if not self.store.delete(movie_id):
            raise PlacesError(404, "movie not found")
        return 200, {"ok": True, "deleted": movie_id}

    def add_moment(self, movie_id: int, b: dict[str, Any]):
        actor, _ = self._actor()
        row = self.store.add_moment(movie_id, {
            "kind": _p._clean_choice(b.get("kind") or "memory", "kind", MOMENT_KINDS),
            "text": _p._clean_str(b.get("text"), "text", MAX_MOMENT, required=True, multiline=True),
            "timestamp_hint": _p._clean_str(b.get("timestamp_hint"), "timestamp_hint", MAX_TIMESTAMP),
            "added_by": actor,
        })
        if row is None:
            raise PlacesError(404, "movie not found")
        return 201, {"ok": True, "moment": present_moment(row), "movie": self._entry(movie_id)}

    def delete_moment(self, movie_id: int, moment_id: int):
        self._actor()
        if not self.store.delete_moment(movie_id, moment_id):
            raise PlacesError(404, "moment not found")
        return 200, {"ok": True, "deleted": moment_id, "movie": self._entry(movie_id)}

    # ------------------------------------------------------------ Seerr

    def _seerr_call(self, name: str, *args: Any, **kw: Any) -> tuple[int, dict[str, Any]]:
        """Call a SeerrClient method; anything it raises (no API key, bad payload) counts as unreachable."""
        client = self._seerr_fn()
        if client is None:
            return 503, {"error": "Seerr is not configured"}
        try:
            code, res = getattr(client, name)(*args, **kw)
        except Exception as e:
            return 502, {"error": f"Seerr failed: {type(e).__name__}"}
        return code, res if isinstance(res, dict) else {}

    def request_seerr(self, movie_id: int):
        self._actor()
        row = self.store.get(movie_id)
        if row is None:
            raise PlacesError(404, "movie not found")
        if not row.get("tmdb_id"):
            raise PlacesError(400, "Pick this title from search first, so Seerr knows which one to request")
        kind, tid = row["media_type"], int(row["tmdb_id"])
        snapshot = self.statuses.snapshot()
        if self.statuses.of(row, snapshot) == "available":
            return 200, {"ok": True, "already": True, "movie": self._present(row)}
        code, res = self._seerr_call("create_request", {"mediaType": kind, "mediaId": tid})
        # 409: someone already asked. No request id: Seerr had nothing left to request (e.g. every season is in).
        already = code == 409 or (code == 200 and res.get("id") is None)
        if code != 200 and not already:
            raise PlacesError(code if code in (403, 404, 503) else 502, str(res.get("error") or "Seerr request failed"))
        if (snapshot or {}).get((kind, tid)) not in ("partial", "grabbing"):
            self.statuses.note(kind, tid, "requested")
        return 200, {"ok": True, "already": already, "movie": self._present(row)}

    def _hits(self, query: str) -> list[dict[str, Any]] | None:
        """TMDB search results (movies and shows only), or None when Seerr is unreachable."""
        code, res = self._seerr_call("search", query, with_collections=False)
        if code != 200:
            return None
        saved = self.store.saved_titles()
        out = []
        for x in res.get("results") or []:
            kind = x.get("mediaType")
            if kind not in MEDIA_TYPE_IDS or not x.get("id"):
                continue
            out.append({
                "tmdb_id": int(x["id"]),
                "media_type": kind,
                "title": x.get("title"),
                "year": x.get("year"),
                "overview": x.get("overview") or None,
                "poster_url": poster_url(x.get("poster")),
                "poster": poster_proxy_url(x.get("poster"), "w154"),
                "seerr_status": x.get("status"),
                "jellyfin_available": on_jellyfin(x.get("status")),
                "movie_id": saved.get((kind, int(x["id"]))),
            })
        return out

    def search(self, query: str):
        self._actor()
        q = re.sub(r"\s+", " ", query).strip()[:200]
        if not q:
            return 200, {"results": [], "warnings": []}
        hits = self._hits(q)
        return 200, {"results": hits or [], "warnings": [SEERR_DOWN] if hits is None else []}

    # ------------------------------------------------------------ resolver

    def _suggestion(self, d: dict[str, Any]) -> dict[str, Any]:
        """Our fields from a Seerr details payload."""
        kind, tid = d["mediaType"], int(d["id"])
        jobs = ("Director",) if kind == "movie" else ("Creator", "Showrunner")
        people: list[str] = []
        for job in jobs:
            people = people or [c["name"] for c in d.get("crew") or [] if job in str(c.get("job") or "").split(", ")]
        imdb = d.get("imdbId")
        if d.get("status"):
            self.statuses.note(kind, tid, str(d["status"]))
        return {
            "title": d.get("title"),
            "media_type": kind,
            "tmdb_id": tid,
            "year": d.get("year"),
            "runtime_min": d.get("runtime"),
            "genres": list(d.get("genres") or [])[:MAX_GENRES],
            "director_or_creator": ", ".join(people[:3]) or None,
            "poster_url": poster_url(d.get("poster")),
            "imdb_url": f"https://www.imdb.com/title/{imdb}/" if imdb and _IMDB_ID_RE.fullmatch(str(imdb)) else None,
            # Letterboxd redirects TMDB ids to the film page; it has no pages for shows.
            "letterboxd_url": f"https://letterboxd.com/tmdb/{tid}/" if kind == "movie" else None,
            "trailer_url": d.get("trailerUrl"),
        }

    def _reply(self, source: str, url: str | None, suggestion: dict[str, Any], *, matched: bool = False,
               results: list[dict[str, Any]] | None = None, warnings: list[str] | None = None,
               overview: str | None = None, status: str | None = None):
        sug = {k: v for k, v in suggestion.items() if v not in (None, "", [])}
        return 200, {
            "ok": True,
            "source": source,
            "url": url,
            "matched": matched,
            "suggestion": sug,
            "poster": poster_proxy_url(sug.get("poster_url")),
            "overview": overview or None,
            "seerr_status": status,
            "jellyfin_available": on_jellyfin(status),
            "results": results or [],
            "warnings": warnings or [],
        }

    def _from_details(self, source: str, url: str | None, d: dict[str, Any], links: dict[str, Any]):
        return self._reply(source, url, {**self._suggestion(d), **links}, matched=True,
                           overview=d.get("overview"), status=d.get("status"))

    def _match(self, source: str, url: str | None, names: list[str], year: int | None, links: dict[str, Any],
               warnings: list[str] | None = None):
        """Search for the likeliest titles. Only an exact title match is filled in; otherwise offer the hits."""
        warnings = list(warnings or [])
        offered: list[dict[str, Any]] = []
        for name in names[:3]:
            hits = self._hits(name)
            if hits is None:
                warnings.append(SEERR_DOWN)
                break
            offered = offered or hits[:8]
            exact = [h for h in hits if title_key(h["title"]) == title_key(name)]
            if year:
                exact = [h for h in exact if h["year"] and abs(h["year"] - year) <= 1]
            if exact:
                code, d = self._seerr_call("details", exact[0]["media_type"], exact[0]["tmdb_id"])
                if code == 200:
                    return self._from_details(source, url, d, links)
        if offered and source != "text":
            warnings.append("Not sure which title this is. Pick it below.")
        elif not warnings and not offered:
            warnings.append("No match found. The link is kept; type the title yourself." if url
                            else "No match found. You can still save it by hand.")
        return self._reply(source, url, {"title": names[0] if names else None, "year": year, **links},
                           results=offered, warnings=warnings)

    def resolve(self, b: dict[str, Any]):
        self._actor()
        if b.get("tmdb_id") not in (None, ""):
            tid = _clean_int(b.get("tmdb_id"), "tmdb_id", 1, 2**31)
            kind = _p._clean_choice(b.get("media_type"), "media_type", MEDIA_TYPE_IDS)
            code, d = self._seerr_call("details", kind, tid)
            if code == 200:
                return self._from_details("tmdb", None, d, {})
            if code == 404:
                raise PlacesError(404, "title not found")
            return self._reply("tmdb", None, {"tmdb_id": tid, "media_type": kind}, warnings=[SEERR_DOWN])

        raw = next((b[k] for k in ("url", "text", "q") if isinstance(b.get(k), str) and b[k].strip()), None)
        if raw is None:
            raise PlacesError(400, "a link or a title is required")
        imdb = re.fullmatch(r"\s*(tt\d{6,10})\s*", raw)
        url, rest = (f"https://www.imdb.com/title/{imdb.group(1)}/", []) if imdb else extract_link(raw)
        if not url:
            title = str(_p._clean_str(raw, "title", MAX_TITLE))
            return self._match("text", None, [_YEAR_RE.sub(" ", title).strip() or title], _year_in(title), {})
        if len(url) > _p.MAX_URL:
            raise PlacesError(400, "url is too long")
        source = link_source(url)
        if source in ("tmdb", "imdb", "letterboxd"):
            return self._resolve_catalogue(source, url, rest)
        # The remaining sources are fetched from here, so refuse private or odd destinations up front.
        parts = urllib.parse.urlsplit(url)
        if parts.username or parts.password:
            raise PlacesError(400, "only public http(s) links are supported")
        try:
            self.fetcher.validate(url)
        except ValueError as e:
            if not str(e).startswith("dns resolution"):
                raise PlacesError(400, "this link points to a private or unsupported address") from None
        if source == "youtube":
            return self._resolve_youtube(url, rest)
        return self._resolve_page(source, url, rest)

    def _resolve_catalogue(self, source: str, url: str, rest: list[str]):
        path = urllib.parse.urlsplit(url).path
        links: dict[str, Any] = {}
        slug = None
        if source == "imdb":
            url = f"https://www.imdb.com/title/{_IMDB_ID_RE.search(path).group(0)}/"  # type: ignore[union-attr]
            links["imdb_url"] = url
        elif source == "letterboxd":
            film = re.search(r"/film/([^/]+)", path)
            if film:  # also drops the reviewer from /<user>/film/<slug>/
                url = f"https://letterboxd.com/film/{film.group(1)}/"
                slug = film.group(1).replace("-", " ")
            links["letterboxd_url"] = url
        code, d = self._seerr_call("resolve_url", {"url": url})
        if code == 200:
            return self._from_details(source, url, d, links)
        return self._match(source, url, [c for t in (*rest, slug) for c in title_candidates(t)],
                           _year_in(" ".join(rest)), links)

    def _resolve_youtube(self, url: str, rest: list[str]):
        vid = youtube_id(url)
        clean = f"https://www.youtube.com/watch?v={vid}" if vid else url
        title = None
        if vid:
            _final, res, _chain, _err = self.fetcher.fetch(
                f"https://www.youtube.com/oembed?format=json&url={urllib.parse.quote(clean, safe='')}",
                accept="application/json", allowed_types={"application/json"},
                deadline=self.fetcher.clock() + _p.RESOLVE_DEADLINE_SEC,
            )
            try:
                title = str(json.loads(res.body).get("title") or "") if res else None
            except (ValueError, AttributeError):
                title = None
        text = title or " | ".join(rest)
        return self._match("youtube", clean, title_candidates(text), _year_in(text), {"trailer_url": clean},
                           None if text else ["Couldn't read that video's title."])

    def _resolve_page(self, source: str, url: str, rest: list[str]):
        reel = source == "instagram"
        if reel:
            url = _p.clean_instagram_url(url)
        final, res, _chain, _err = self.fetcher.fetch(
            url, user_agent=_p.PREVIEW_BOT_UA if reel else _p.BROWSER_UA,
            deadline=self.fetcher.clock() + _p.RESOLVE_DEADLINE_SEC,
            stop_redirect=(lambda u: "/accounts/login" in u or "/challenge" in u) if reel else None,
        )
        if not reel and link_source(final) in ("tmdb", "imdb", "letterboxd"):  # came through a shortener
            return self._resolve_catalogue(link_source(final), final, rest)
        title = desc = None
        if res is not None:
            meta, title_tag = _p._parse_meta(res.body, res.content_type)
            title = _p._txt(meta.get("og:title") or meta.get("twitter:title") or title_tag, 1200)
            desc = _p._txt(meta.get("og:description") or meta.get("description"), 1200)
        if reel:
            text = "\n".join(t for t in (*rest, title, desc) if t)
            names = caption_candidates(text)
            links = {"trailer_url": url}
        else:
            text = title or " | ".join(rest)
            names = title_candidates(text)
            links = {"notes": final}
        return self._match(source, url, names, _year_in(text) if names else None, links,
                           None if res is not None or names else ["That page didn't share any details."])

    # ------------------------------------------------------------ posters

    def poster_file(self, qs: dict[str, list[str]]) -> tuple[int, Any]:
        """(200, (bytes, content_type)) or (status, {error}). Only ever fetches image.tmdb.org."""
        path = str((qs.get("path") or [""])[0])
        size = str((qs.get("size") or [""])[0]) or DEFAULT_POSTER_SIZE
        if not path.startswith("/") or poster_path(path) is None or size not in POSTER_SIZES:
            return 400, {"error": "not a TMDB poster"}
        root = self.store.posters_dir
        file = os.path.join(root, hashlib.sha256(f"{size}{path}".encode()).hexdigest()[:32])
        # Duplicate requests for a cold poster share the same download, even if the disk is full.
        with self._poster_lock:
            pending = self._pending_posters.get(file)
            if pending is None:
                self._pending_posters[file] = future = Future()
        if pending is not None:
            return pending.result()
        try:
            result = self._fetch_poster(path, size, root, file)
            future.set_result(result)
            return result
        except BaseException as exc:
            future.set_exception(exc)
            raise
        finally:
            with self._poster_lock:
                del self._pending_posters[file]

    def _fetch_poster(self, path: str, size: str, root: str, file: str) -> tuple[int, Any]:
        try:
            with open(file, "rb") as fh:
                data = fh.read(_p.MAX_THUMB_BYTES + 1)
            mime = self._image_type(data)
            if mime:
                os.utime(file)  # keep posters that are in use when pruning
                return 200, (data, mime)
        except OSError:
            pass
        _final, res, _chain, err = self.fetcher.fetch(
            f"https://{POSTER_HOST}/t/p/{size}{path}", accept="image/*", allowed_types=set(_p.IMAGE_TYPES),
            max_bytes=_p.MAX_THUMB_BYTES, deadline=self.fetcher.clock() + 8.0,
        )
        mime = self._image_type(res.body) if res else None
        if res is None or mime is None:
            return (404 if err == "http 404" else 502), {"error": "poster unavailable"}
        try:
            self._cache_poster(root, file, res.body)
        except OSError:
            pass  # a full disk must not hide the poster
        return 200, (res.body, mime)

    @staticmethod
    def _image_type(data: bytes) -> str | None:
        return next((m for m in _p.IMAGE_TYPES if _p._looks_like_image(data, m)), None)

    @staticmethod
    def _cache_poster(root: str, file: str, data: bytes) -> None:
        os.makedirs(root, mode=0o700, exist_ok=True)
        tmp = f"{file}.{threading.get_ident()}.tmp"
        with os.fdopen(os.open(tmp, os.O_CREAT | os.O_WRONLY | os.O_TRUNC, 0o600), "wb") as fh:
            fh.write(data)
        os.replace(tmp, file)
        files = [e for e in os.scandir(root) if not e.name.endswith(".tmp")]
        if len(files) > POSTER_CACHE_FILES:
            def used(e: os.DirEntry[str]) -> float:
                try:
                    return e.stat().st_mtime
                except OSError:
                    return 0.0

            for e in sorted(files, key=used)[: len(files) - POSTER_CACHE_FILES * 9 // 10]:
                try:
                    os.unlink(e.path)
                except OSError:
                    pass
