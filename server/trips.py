"""Shared Trips scrapbook ("Away Together") for Ayush & Amrita: `/pc/api/trips/*`.

The fourth sibling of `places.py`, `movies.py` and `activities.py`. Trips live in the Places database
(`places.db`, `PCAPI_PLACES_DB`) in their own tables, with photos in `trips_photos/` and ticket attachments in
`trips_files/` beside it. Identity, per-person ratings, board positions, comments and photos follow the same
rules as Places (`places.PhotoLogbook`).

A trip can carry tickets and bookings (train, flight, stay, ...), each with an optional PDF or image attachment.

`hidden_from_partner` keeps a surprise to the admin: such a trip, its tickets, photos and files answer 404 to
anyone who isn't an admin, and never appear in their list. Only an admin can set or clear it.
"""

from __future__ import annotations

import os
import re
import secrets
import sqlite3
import threading
import time
import urllib.parse
from typing import Any, Callable

import places as _p
import ticket_parse
from places import PEOPLE, PlacesError, UploadPart

STATUSES: tuple[tuple[str, str], ...] = (("planned", "Planned"), ("upcoming", "Upcoming"), ("completed", "Completed"))
TICKET_TYPES: tuple[tuple[str, str], ...] = (
    ("train", "Train"), ("flight", "Flight"), ("stay", "Stay"), ("bus", "Bus"), ("activity", "Activity"),
    ("other", "Other"),
)
SORTS = ("recent", "start", "rating", "title")

MAX_TITLE = 160
MAX_DESTINATION = 120
MAX_STAY_NAME = 160
MAX_CONFIRMATION = 80
MAX_TICKET_TITLE = 160
MAX_TICKETS_PER_TRIP = 100
MAX_PRICE = 10_000_000
MAX_FILE_BYTES = 15 * 1024 * 1024
MAX_FILE_UPLOAD_BODY = MAX_FILE_BYTES + 512 * 1024
MAX_FILE_NAME = 120

# Sniffed kind -> (stored extension, served Content-Type).
FILE_KINDS: dict[str, tuple[str, str]] = {
    "pdf": ("pdf", "application/pdf"),
    "jpeg": ("jpg", "image/jpeg"),
    "png": ("png", "image/png"),
    "webp": ("webp", "image/webp"),
}


def _ids(options: tuple[tuple[str, str], ...]) -> tuple[str, ...]:
    return tuple(k for k, _ in options)


def default_db_path() -> str:
    """Trips share the Places database file."""
    return _p.default_db_path()


def default_photos_dir(db_path: str) -> str:
    env = (os.environ.get("PCAPI_TRIPS_PHOTOS_DIR") or "").strip()
    return env or os.path.join(os.path.dirname(os.path.abspath(db_path)), "trips_photos")


def default_files_dir(db_path: str) -> str:
    env = (os.environ.get("PCAPI_TRIPS_FILES_DIR") or "").strip()
    return env or os.path.join(os.path.dirname(os.path.abspath(db_path)), "trips_files")


# ---------------------------------------------------------------- store

SCHEMA = """
CREATE TABLE IF NOT EXISTS trips (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  title TEXT NOT NULL,
  destination TEXT,
  status TEXT NOT NULL DEFAULT 'planned' CHECK (status IN ('planned','upcoming','completed')),
  start_date TEXT,
  end_date TEXT,
  stay_name TEXT,
  stay_url TEXT,
  stay_confirmation TEXT,
  notes TEXT,
  rating_ayush INTEGER CHECK (rating_ayush IS NULL OR rating_ayush BETWEEN 1 AND 5),
  rating_amrita INTEGER CHECK (rating_amrita IS NULL OR rating_amrita BETWEEN 1 AND 5),
  hidden_from_partner INTEGER NOT NULL DEFAULT 0 CHECK (hidden_from_partner IN (0,1)),
  pinned INTEGER NOT NULL DEFAULT 0,
  board_x REAL,
  board_y REAL,
  added_by TEXT NOT NULL CHECK (added_by IN ('ayush','amrita')),
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_trips_status ON trips(status, start_date, id);
CREATE TABLE IF NOT EXISTS trip_photos (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  trip_id INTEGER NOT NULL REFERENCES trips(id) ON DELETE CASCADE,
  uploaded_by TEXT NOT NULL CHECK (uploaded_by IN ('ayush','amrita')),
  caption TEXT,
  is_cover INTEGER NOT NULL DEFAULT 0,
  position INTEGER NOT NULL DEFAULT 0,
  width INTEGER,
  height INTEGER,
  filename TEXT NOT NULL,
  thumb_filename TEXT NOT NULL,
  taken_at INTEGER,
  created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_trip_photos_trip ON trip_photos(trip_id, position, id);
CREATE TABLE IF NOT EXISTS trip_comments (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  trip_id INTEGER NOT NULL REFERENCES trips(id) ON DELETE CASCADE,
  body TEXT NOT NULL,
  added_by TEXT NOT NULL CHECK (added_by IN ('ayush','amrita')),
  created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_trip_comments_trip ON trip_comments(trip_id, id);
CREATE TABLE IF NOT EXISTS trip_tickets (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  trip_id INTEGER NOT NULL REFERENCES trips(id) ON DELETE CASCADE,
  type TEXT NOT NULL DEFAULT 'other' CHECK (type IN ('train','flight','stay','bus','activity','other')),
  title TEXT NOT NULL,
  confirmation TEXT,
  starts_at TEXT,
  price REAL CHECK (price IS NULL OR price >= 0),
  notes TEXT,
  file_name TEXT,
  file_original TEXT,
  file_mime TEXT,
  file_size INTEGER,
  added_by TEXT NOT NULL CHECK (added_by IN ('ayush','amrita')),
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_trip_tickets_trip ON trip_tickets(trip_id, starts_at, id);
"""

TRIP_COLUMNS = (
    "title", "destination", "status", "start_date", "end_date", "stay_name", "stay_url", "stay_confirmation", "notes",
    "rating_ayush", "rating_amrita", "hidden_from_partner", "pinned", "board_x", "board_y", "added_by",
)
TICKET_COLUMNS = ("type", "title", "confirmation", "starts_at", "price", "notes")
FILE_COLUMNS = ("file_name", "file_original", "file_mime", "file_size")


class TripsStore(_p.PhotoStore):
    SCHEMA = SCHEMA
    TABLE = "trips"
    ENTRY = "trip"
    CHILDREN = (("photos", "position, id"), ("comments", "id"), ("tickets", "starts_at IS NULL, starts_at, id"))

    def __init__(self, db_path: str | None = None, clock: Callable[[], float] = time.time,
                 photos_dir: str | None = None, files_dir: str | None = None) -> None:
        super().__init__(db_path or default_db_path(), clock)
        self.photos_dir = photos_dir or default_photos_dir(self.path)
        self.files_dir = files_dir or default_files_dir(self.path)

    def get(self, trip_id: int) -> dict[str, Any] | None:
        return next(iter(self._entries(trip_id)), None)

    def create(self, fields: dict[str, Any]) -> dict[str, Any]:
        now = self._now()
        row = {**{k: fields[k] for k in TRIP_COLUMNS if k in fields}, "created_at": now, "updated_at": now}
        with self.tx() as c:
            cur = c.execute(f"INSERT INTO trips ({', '.join(row)}) VALUES ({', '.join('?' * len(row))})",
                            list(row.values()))
            tid = int(cur.lastrowid)
        return self.get(tid) or {}

    def update(self, trip_id: int, fields: dict[str, Any]) -> dict[str, Any] | None:
        cols = [c for c in TRIP_COLUMNS if c in fields]
        with self.tx() as c:
            if not self._exists(c, trip_id):
                return None
            sets = [f"{k}=?" for k in cols]
            vals: list[Any] = [fields[k] for k in cols]
            if not cols or any(k not in _p.BOARD_COLUMNS for k in cols):
                sets.append("updated_at=?")
                vals.append(self._now())
            c.execute(f"UPDATE trips SET {', '.join(sets)} WHERE id=?", vals + [trip_id])
        return self.get(trip_id)

    def delete(self, trip_id: int) -> dict[str, Any] | None:
        with self.tx() as c:
            rows = self._entries(trip_id)
            if not rows:
                return None
            c.execute("DELETE FROM trips WHERE id=?", (trip_id,))
        return rows[0]

    # ------------------------------------------------------------ tickets

    def get_ticket(self, trip_id: int, ticket_id: int) -> dict[str, Any] | None:
        with self._lock:
            row = self._conn.execute(
                "SELECT * FROM trip_tickets WHERE id=? AND trip_id=?", (ticket_id, trip_id)).fetchone()
        return dict(row) if row else None

    def add_ticket(self, trip_id: int, fields: dict[str, Any]) -> dict[str, Any] | None:
        now = self._now()
        row = {**{k: fields[k] for k in (*TICKET_COLUMNS, "added_by") if k in fields}, "trip_id": trip_id,
               "created_at": now, "updated_at": now}
        with self.tx() as c:
            if not self._exists(c, trip_id):
                return None
            n = int(c.execute("SELECT COUNT(*) FROM trip_tickets WHERE trip_id=?", (trip_id,)).fetchone()[0])
            if n >= MAX_TICKETS_PER_TRIP:
                raise PlacesError(409, f"At most {MAX_TICKETS_PER_TRIP} tickets can be saved on a trip")
            cur = c.execute(f"INSERT INTO trip_tickets ({', '.join(row)}) VALUES ({', '.join('?' * len(row))})",
                            list(row.values()))
            self._touch(c, trip_id, now)
            out = c.execute("SELECT * FROM trip_tickets WHERE id=?", (int(cur.lastrowid),)).fetchone()
        return dict(out)

    def update_ticket(self, trip_id: int, ticket_id: int, fields: dict[str, Any]) -> tuple[dict, dict] | None:
        """(old row, new row), or None when the ticket isn't on this trip."""
        cols = [k for k in (*TICKET_COLUMNS, *FILE_COLUMNS) if k in fields]
        now = self._now()
        with self.tx() as c:
            old = c.execute("SELECT * FROM trip_tickets WHERE id=? AND trip_id=?", (ticket_id, trip_id)).fetchone()
            if old is None:
                return None
            sets = [f"{k}=?" for k in cols] + ["updated_at=?"]
            c.execute(f"UPDATE trip_tickets SET {', '.join(sets)} WHERE id=?",
                      [fields[k] for k in cols] + [now, ticket_id])
            self._touch(c, trip_id, now)
            new = c.execute("SELECT * FROM trip_tickets WHERE id=?", (ticket_id,)).fetchone()
        return dict(old), dict(new)

    def delete_ticket(self, trip_id: int, ticket_id: int) -> dict[str, Any] | None:
        with self.tx() as c:
            row = c.execute("SELECT * FROM trip_tickets WHERE id=? AND trip_id=?", (ticket_id, trip_id)).fetchone()
            if row is None:
                return None
            c.execute("DELETE FROM trip_tickets WHERE id=?", (ticket_id,))
            self._touch(c, trip_id, self._now())
        return dict(row)


# ---------------------------------------------------------------- presentation


def ticket_file_url(trip_id: int, ticket_id: int) -> str:
    return f"/pc/api/trips/{int(trip_id)}/tickets/{int(ticket_id)}/file"


def present_ticket(row: dict[str, Any]) -> dict[str, Any]:
    who = str(row.get("added_by") or "ayush")
    tid, kid = int(row["trip_id"]), int(row["id"])
    price = row.get("price")
    attached = row.get("file_name")
    return {
        "id": kid,
        "trip_id": tid,
        "type": row["type"],
        "type_label": dict(TICKET_TYPES)[row["type"]],
        "title": row["title"],
        "confirmation": row.get("confirmation"),
        "starts_at": row.get("starts_at"),
        "price": None if price is None else float(price),
        "notes": row.get("notes"),
        "file": {
            # The stored name changes with every upload, so it doubles as a cache-busting version.
            "url": f"{ticket_file_url(tid, kid)}?v={str(attached).split('-', 1)[-1].split('.', 1)[0][:12]}",
            "name": row.get("file_original") or "attachment",
            "mime": row.get("file_mime"),
            "size": int(row.get("file_size") or 0),
        } if attached else None,
        "added_by": who,
        "added_by_name": PEOPLE.get(who, who.title()),
        "created_at": int(row.get("created_at") or 0),
        "updated_at": int(row.get("updated_at") or 0),
    }


def present_trip(row: dict[str, Any]) -> dict[str, Any]:
    who = str(row.get("added_by") or "ayush")
    ra, rb = row.get("rating_ayush"), row.get("rating_amrita")
    photos = [_p.present_photo(ph, "trips", "trip_id") for ph in row.get("photos") or []]
    cover = next((ph for ph in photos if ph["is_cover"]), photos[0] if photos else None)
    tickets = [present_ticket(t) for t in row.get("tickets") or []]
    return {
        "id": int(row["id"]),
        "title": row["title"],
        "destination": row.get("destination"),
        "status": row["status"],
        "status_label": dict(STATUSES)[row["status"]],
        "start_date": row.get("start_date"),
        "end_date": row.get("end_date"),
        "stay_name": row.get("stay_name"),
        "stay_url": row.get("stay_url"),
        "stay_confirmation": row.get("stay_confirmation"),
        "notes": row.get("notes"),
        "rating_ayush": ra,
        "rating_amrita": rb,
        "rating_avg": _p._rating_avg(ra, rb),
        "hidden_from_partner": bool(row.get("hidden_from_partner")),
        "pinned": bool(row.get("pinned")),
        "board_x": row.get("board_x"),
        "board_y": row.get("board_y"),
        "added_by": who,
        "added_by_name": PEOPLE.get(who, who.title()),
        "created_at": int(row.get("created_at") or 0),
        "updated_at": int(row.get("updated_at") or 0),
        "photos": photos,
        "photo_count": len(photos),
        "comments": [_p.present_comment(c) for c in row.get("comments") or []],
        "tickets": tickets,
        "ticket_count": len(tickets),
        "tickets_total": round(sum(t["price"] or 0 for t in tickets), 2),
        "cover_photo_id": cover["id"] if cover else None,
        "cover_url": cover["url"] if cover else None,
        "cover_thumb_url": cover["thumb_url"] if cover else None,
    }


# ---------------------------------------------------------------- validation


def _clean_datetime(raw: Any, field: str) -> str | None:
    """`YYYY-MM-DD` or `YYYY-MM-DDTHH:MM` (seconds and a space separator are accepted and dropped)."""
    if raw is None or raw == "":
        return None
    if not isinstance(raw, str):
        raise PlacesError(400, f"{field} must be YYYY-MM-DD or YYYY-MM-DDTHH:MM")
    m = re.fullmatch(r"\s*(\d{4}-\d{2}-\d{2})(?:[T ](\d{2}):(\d{2})(?::\d{2}(?:\.\d+)?)?)?\s*", raw)
    if not m:
        raise PlacesError(400, f"{field} must be YYYY-MM-DD or YYYY-MM-DDTHH:MM")
    day = _p._clean_date(m.group(1), field)
    if m.group(2) is None:
        return day
    hh, mm = int(m.group(2)), int(m.group(3))
    if hh > 23 or mm > 59:
        raise PlacesError(400, f"{field} has an invalid time")
    return f"{day}T{hh:02d}:{mm:02d}"


def _clean_price(raw: Any) -> float | None:
    if raw is None or raw == "":
        return None
    if isinstance(raw, bool):
        raise PlacesError(400, "price must be a number")
    try:
        v = float(str(raw).replace(",", "").replace("₹", "").strip()) if isinstance(raw, str) else float(raw)
    except (TypeError, ValueError):
        raise PlacesError(400, "price must be a number") from None
    if v != v or v < 0 or v > MAX_PRICE:
        raise PlacesError(400, f"price must be between 0 and {MAX_PRICE}")
    return round(v, 2)


def sniff_file(data: bytes) -> str | None:
    """'pdf' | 'jpeg' | 'png' | 'webp' | None, by magic bytes only."""
    if data[:5] == b"%PDF-":
        return "pdf"
    kind = _p.sniff_image(data)
    return kind if kind in FILE_KINDS else None


def _safe_file_name(name: str) -> bool:
    return bool(re.fullmatch(r"\d{1,19}-[0-9a-f]{16}\.(?:pdf|jpg|png|webp)", name or ""))


def _display_name(raw: str | None, ext: str) -> str:
    """A tidy name for the download: no paths, no control characters, the extension we actually serve."""
    base = os.path.basename(str(raw or "").replace("\\", "/")).strip()
    base = re.sub(r"[\x00-\x1f\x7f\"]", "", base)
    stem = os.path.splitext(base)[0].strip()[:MAX_FILE_NAME - 5] or "ticket"
    return f"{stem}.{ext}"


# ---------------------------------------------------------------- service

_ENTRY_RE = re.compile(r"/api/trips/(\d{1,19})")
_ANY_ENTRY_RE = re.compile(r"/api/trips/(\d{1,19})(?:/.*)?")
_COMMENTS_RE = re.compile(r"/api/trips/(\d{1,19})/comments")
_COMMENT_RE = re.compile(r"/api/trips/(\d{1,19})/comments/(\d{1,19})")
_PHOTOS_RE = re.compile(r"/api/trips/(\d{1,19})/photos")
_PHOTO_RE = re.compile(r"/api/trips/(\d{1,19})/photos/(\d{1,19})")
_TICKETS_RE = re.compile(r"/api/trips/(\d{1,19})/tickets")
_TICKET_RE = re.compile(r"/api/trips/(\d{1,19})/tickets/(\d{1,19})")
_TICKET_FILE_RE = re.compile(r"/api/trips/(\d{1,19})/tickets/(\d{1,19})/file")

_WRONG_METHOD = (405, {"error": "method not allowed"})
PARSE_TICKET_PATH = "/api/trips/parse-ticket"


def is_trips_path(path: str) -> bool:
    return path == "/api/trips" or path.startswith("/api/trips/")


def match_photo_path(path: str) -> tuple[int, int] | None:
    m = _PHOTO_RE.fullmatch(path or "")
    return (int(m.group(1)), int(m.group(2))) if m else None


def match_photos_upload_path(path: str) -> int | None:
    m = _PHOTOS_RE.fullmatch(path or "")
    return int(m.group(1)) if m else None


def match_ticket_file_path(path: str) -> tuple[int, int] | None:
    m = _TICKET_FILE_RE.fullmatch(path or "")
    return (int(m.group(1)), int(m.group(2))) if m else None


def _id(raw: str, noun: str = "trip") -> int:
    v = int(raw)
    if not 0 < v <= 2**62:
        raise PlacesError(404, f"{noun} not found")
    return v


class TripsService(_p.PhotoLogbook):
    NOUN = "trip"

    def __init__(
        self,
        store: TripsStore | None = None,
        clock: Callable[[], float] = time.time,
        principal_fn: Callable[[], Any] | None = None,
    ) -> None:
        self._store = store
        self._store_lock = threading.Lock()
        self.clock = clock
        self._principal_fn = principal_fn or (
            _p._auth_users_mod.get_current_principal if _p._auth_users_mod is not None else (lambda: None)
        )

    @property
    def store(self) -> TripsStore:  # type: ignore[override]
        if self._store is None:
            with self._store_lock:
                if self._store is None:
                    self._store = TripsStore(clock=self.clock)
        return self._store

    def _present(self, row: dict[str, Any]) -> dict[str, Any]:
        return present_trip(row)

    # ------------------------------------------------------------ surprise trips

    def _guard(self, trip_id: int) -> tuple[str, bool]:
        """The actor, after checking the trip exists and is theirs to see. A hidden trip is simply not there."""
        actor, is_admin = self._actor()
        row = self.store.parent(trip_id)
        if row is None or (row.get("hidden_from_partner") and not is_admin):
            raise PlacesError(404, "trip not found")
        return actor, is_admin

    # ------------------------------------------------------------ routing

    def route(self, method: str, path: str, body: dict[str, Any] | None, qs: dict[str, list[str]] | None):
        """Return (status, payload) for `/api/trips*` paths, else None."""
        if not is_trips_path(path):
            return None
        m = "GET" if method.upper() == "HEAD" else method.upper()
        try:
            return self._dispatch(m, path, body if isinstance(body, dict) else {}, qs or {})
        except PlacesError as e:
            return e.status, {"error": e.message}
        except sqlite3.Error as e:
            return 500, {"error": f"trips database error: {type(e).__name__}"}

    def _dispatch(self, m: str, path: str, b: dict[str, Any], q: dict[str, list[str]]):
        if path == "/api/trips":
            if m == "GET":
                return self.list_trips(q)
            return self.create_trip(b) if m == "POST" else _WRONG_METHOD
        if path == PARSE_TICKET_PATH:
            # The file itself is read by the HTTP layer (`parse_ticket`); a JSON POST lands here.
            if m != "POST":
                return _WRONG_METHOD
            return 415, {"error": "send the PDF or image as multipart/form-data or as the raw request body"}
        mt = _ANY_ENTRY_RE.fullmatch(path)
        if mt is None:
            return 404, {"error": "not found"}
        tid = _id(mt.group(1))
        # Every route below names one trip: it must exist and be visible before anything else happens.
        self._guard(tid)
        if _COMMENTS_RE.fullmatch(path):
            return self.add_comment(tid, b) if m == "POST" else _WRONG_METHOD
        mt = _COMMENT_RE.fullmatch(path)
        if mt:
            return self.delete_comment(tid, _id(mt.group(2), "comment")) if m == "DELETE" else _WRONG_METHOD
        if _PHOTOS_RE.fullmatch(path):
            if m == "GET":
                return self.list_photos(tid)
            return (415, {"error": "send photos as multipart/form-data"}) if m == "POST" else _WRONG_METHOD
        mt = _PHOTO_RE.fullmatch(path)
        if mt:
            phid = _id(mt.group(2), "photo")
            if m == "PATCH":
                return self.update_photo(tid, phid, b)
            if m == "DELETE":
                return self.delete_photo(tid, phid)
            return (406, {"error": "photo bytes are served by the HTTP layer"}) if m == "GET" else _WRONG_METHOD
        if _TICKETS_RE.fullmatch(path):
            if m == "GET":
                return self.list_tickets(tid)
            return self.add_ticket(tid, b) if m == "POST" else _WRONG_METHOD
        mt = _TICKET_FILE_RE.fullmatch(path)
        if mt:
            kid = _id(mt.group(2), "ticket")
            if m == "DELETE":
                return self.delete_ticket_file(tid, kid)
            if m == "POST":
                return 415, {"error": "send the attachment as multipart/form-data"}
            return (406, {"error": "file bytes are served by the HTTP layer"}) if m == "GET" else _WRONG_METHOD
        mt = _TICKET_RE.fullmatch(path)
        if mt:
            kid = _id(mt.group(2), "ticket")
            if m == "GET":
                return self.get_ticket(tid, kid)
            if m == "PATCH":
                return self.update_ticket(tid, kid, b)
            return self.delete_ticket(tid, kid) if m == "DELETE" else _WRONG_METHOD
        if _ENTRY_RE.fullmatch(path):
            if m == "GET":
                return self.get_trip(tid)
            if m == "PATCH":
                return self.update_trip(tid, b)
            return self.delete_trip(tid) if m == "DELETE" else _WRONG_METHOD
        return 404, {"error": "not found"}

    # ------------------------------------------------------------ list / read

    def list_trips(self, qs: dict[str, list[str]]):
        _, is_admin = self._actor()

        def choice(key: str, options: tuple[str, ...]) -> str:
            v = str((qs.get(key) or [""])[0] or "").strip().lower()
            if v in ("", "all"):
                return ""
            if v not in options:
                raise PlacesError(400, f"{key} must be one of: all, {', '.join(options)}")
            return v

        want = {"status": choice("status", _ids(STATUSES)), "added_by": choice("added_by", tuple(PEOPLE))}
        query = str((qs.get("q") or [""])[0]).strip().lower()[:120]
        sort = choice("sort", SORTS) or "recent"
        everything = [present_trip(r) for r in self.store.list_all()
                      if is_admin or not r.get("hidden_from_partner")]

        def matches_search(t: dict[str, Any]) -> bool:
            hay = [t["title"], t["destination"] or "", t["notes"] or "", t["stay_name"] or "",
                   *(k["title"] for k in t["tickets"]), *(k["notes"] or "" for k in t["tickets"]),
                   *(ph["caption"] or "" for ph in t["photos"]), *(c["body"] for c in t["comments"])]
            return query in " ".join(hay).lower()

        candidates = [t for t in everything if matches_search(t)] if query else everything
        found = _p._matching(candidates, want)
        found.sort(key=lambda t: (t["created_at"], t["id"]), reverse=True)
        if sort == "title":
            found.sort(key=lambda t: t["title"].casefold())
        elif sort == "rating":
            found.sort(key=lambda t: -_p._sort_score(t))
        elif sort == "start":
            # Soonest first; undated trips go last.
            found.sort(key=lambda t: (t["start_date"] is None, t["start_date"] or ""))
        found.sort(key=lambda t: not t["pinned"])

        by_status = _p._matching(candidates, want, "status") if want["status"] else found
        by_person = _p._matching(candidates, want, "added_by") if want["added_by"] else found
        meta = {
            "statuses": _p._facet(by_status, "status", STATUSES),
            "ticket_types": [{"id": k, "label": v} for k, v in TICKET_TYPES],
            "people": [{"id": k, "name": v} for k, v in PEOPLE.items()],
            "counts": {
                "all": len(by_status),
                **{k: sum(t["status"] == k for t in by_status) for k in _ids(STATUSES)},
                "ayush": sum(t["added_by"] == "ayush" for t in by_person),
                "amrita": sum(t["added_by"] == "amrita" for t in by_person),
                "total": len(everything),
                "hidden": sum(t["hidden_from_partner"] for t in everything),
                "tickets": sum(t["ticket_count"] for t in everything),
                "photos": sum(t["photo_count"] for t in everything),
            },
        }
        return 200, {"trips": found, "meta": meta}

    def get_trip(self, trip_id: int):
        entry = self._entry(trip_id)
        if entry is None:
            raise PlacesError(404, "trip not found")
        return 200, {"trip": entry}

    # ------------------------------------------------------------ trip writes

    def _trip_fields(self, b: dict[str, Any], current: dict[str, Any] | None, actor: str,
                     is_admin: bool) -> dict[str, Any]:
        f: dict[str, Any] = {}
        creating = current is None
        if creating or "title" in b:
            f["title"] = _p._clean_str(b.get("title"), "title", MAX_TITLE, required=True)
        if creating or "status" in b:
            f["status"] = _p._clean_choice(b.get("status") or ("planned" if creating else None), "status",
                                           _ids(STATUSES))
        for key, limit in (("destination", MAX_DESTINATION), ("stay_name", MAX_STAY_NAME),
                           ("stay_confirmation", MAX_CONFIRMATION)):
            if key in b:
                f[key] = _p._clean_str(b.get(key), key, limit)
        if "stay_url" in b:
            f["stay_url"] = _p._clean_url(b.get("stay_url"), "stay_url")
        if "notes" in b:
            f["notes"] = _p._clean_str(b.get("notes"), "notes", _p.MAX_NOTES, multiline=True)
        for key in ("start_date", "end_date"):
            if key in b:
                f[key] = _p._clean_date(b.get(key), key)
        start = f["start_date"] if "start_date" in f else (current or {}).get("start_date")
        end = f["end_date"] if "end_date" in f else (current or {}).get("end_date")
        if start and end and end < start:
            raise PlacesError(400, "end_date can't be before start_date")
        if "pinned" in b:
            f["pinned"] = int(_p._clean_bool(b.get("pinned"), "pinned"))
        if "hidden_from_partner" in b:
            hidden = bool(b.get("hidden_from_partner")) and _p._clean_bool(b.get("hidden_from_partner"),
                                                                          "hidden_from_partner")
            if not is_admin:
                # A partner may PATCH back the false they were shown, but never hide a trip.
                if hidden:
                    raise PlacesError(403, "Forbidden: only an admin can hide a trip")
            else:
                f["hidden_from_partner"] = int(hidden)
        f.update(self._board_fields(b))
        f.update(self._added_by_field(b, current, actor, is_admin))
        f.update(self._rating_fields(b, current, actor, is_admin))
        return f

    def create_trip(self, b: dict[str, Any]):
        actor, is_admin = self._actor()
        row = self.store.create(self._trip_fields(b, None, actor, is_admin))
        return 201, {"ok": True, "trip": present_trip(row)}

    def update_trip(self, trip_id: int, b: dict[str, Any]):
        actor, is_admin = self._actor()
        current = self.store.parent(trip_id)
        row = self.store.update(trip_id, self._trip_fields(b, current, actor, is_admin)) if current else None
        if row is None:
            raise PlacesError(404, "trip not found")
        return 200, {"ok": True, "trip": present_trip(row)}

    def delete_trip(self, trip_id: int):
        self._actor()
        row = self.store.delete(trip_id)
        if row is None:
            raise PlacesError(404, "trip not found")
        for ph in row["photos"]:
            self._remove_photo_files(ph)
        for t in row["tickets"]:
            self._remove_ticket_file(t.get("file_name"))
        return 200, {"ok": True, "deleted": trip_id}

    # ------------------------------------------------------------ photos (guarded)

    def upload_photos(self, entry_id: int, parts: list[UploadPart]):
        self._guard(entry_id)
        return super().upload_photos(entry_id, parts)

    def photo_file(self, entry_id: int, photo_id: int, thumb: bool = False) -> tuple[int, Any]:
        try:
            self._guard(entry_id)
        except PlacesError as e:
            return e.status, {"error": e.message}
        return super().photo_file(entry_id, photo_id, thumb)

    # ------------------------------------------------------------ tickets

    def _ticket_fields(self, b: dict[str, Any], creating: bool) -> dict[str, Any]:
        f: dict[str, Any] = {}
        if creating or "title" in b:
            f["title"] = _p._clean_str(b.get("title"), "title", MAX_TICKET_TITLE, required=True)
        if creating or "type" in b:
            f["type"] = _p._clean_choice(b.get("type") or ("other" if creating else None), "type",
                                         _ids(TICKET_TYPES))
        if "confirmation" in b:
            f["confirmation"] = _p._clean_str(b.get("confirmation"), "confirmation", MAX_CONFIRMATION)
        if "starts_at" in b:
            f["starts_at"] = _clean_datetime(b.get("starts_at"), "starts_at")
        if "price" in b:
            f["price"] = _clean_price(b.get("price"))
        if "notes" in b:
            f["notes"] = _p._clean_str(b.get("notes"), "notes", _p.MAX_NOTES, multiline=True)
        return f

    def _ticket_reply(self, trip_id: int, ticket_id: int, status: int = 200):
        entry = self._entry(trip_id) or {}
        ticket = next((t for t in entry.get("tickets", []) if t["id"] == ticket_id), None)
        return status, {"ok": True, "ticket": ticket, "trip": entry}

    def list_tickets(self, trip_id: int):
        entry = self._entry(trip_id)
        if entry is None:
            raise PlacesError(404, "trip not found")
        return 200, {"tickets": entry["tickets"]}

    def get_ticket(self, trip_id: int, ticket_id: int):
        row = self.store.get_ticket(trip_id, ticket_id)
        if row is None:
            raise PlacesError(404, "ticket not found")
        return 200, {"ticket": present_ticket(row)}

    def add_ticket(self, trip_id: int, b: dict[str, Any]):
        actor, _ = self._actor()
        row = self.store.add_ticket(trip_id, {**self._ticket_fields(b, True), "added_by": actor})
        if row is None:
            raise PlacesError(404, "trip not found")
        return self._ticket_reply(trip_id, int(row["id"]), 201)

    def update_ticket(self, trip_id: int, ticket_id: int, b: dict[str, Any]):
        self._actor()
        res = self.store.update_ticket(trip_id, ticket_id, self._ticket_fields(b, False))
        if res is None:
            raise PlacesError(404, "ticket not found")
        return self._ticket_reply(trip_id, ticket_id)

    def delete_ticket(self, trip_id: int, ticket_id: int):
        self._actor()
        row = self.store.delete_ticket(trip_id, ticket_id)
        if row is None:
            raise PlacesError(404, "ticket not found")
        self._remove_ticket_file(row.get("file_name"))
        return 200, {"ok": True, "deleted": ticket_id, "trip": self._entry(trip_id)}

    # ------------------------------------------------------------ ticket attachments

    def _file_path(self, name: str | None) -> str | None:
        if not name or not _safe_file_name(str(name)):
            return None
        root = os.path.realpath(self.store.files_dir)
        path = os.path.realpath(os.path.join(root, str(name)))
        return path if os.path.dirname(path) == root else None

    def _remove_ticket_file(self, name: str | None) -> None:
        path = self._file_path(name)
        if path:
            try:
                os.unlink(path)
            except OSError:
                pass

    def _write_file(self, name: str, data: bytes) -> None:
        root = self.store.files_dir
        os.makedirs(root, mode=0o700, exist_ok=True)
        try:
            os.chmod(root, 0o700)
        except OSError:
            pass
        path = os.path.join(root, name)
        tmp = path + ".tmp"
        try:
            fd = os.open(tmp, os.O_CREAT | os.O_WRONLY | os.O_TRUNC, 0o600)
            with os.fdopen(fd, "wb") as fh:
                fh.write(data)
            os.replace(tmp, path)
        except OSError:
            try:
                os.unlink(tmp)
            except OSError:
                pass
            raise

    def upload_ticket_file(self, trip_id: int, ticket_id: int, parts: list[UploadPart]):
        """POST /api/trips/<id>/tickets/<ticket>/file (multipart, one `file` part): attach or replace a PDF/image."""
        try:
            self._guard(trip_id)
            if self.store.get_ticket(trip_id, ticket_id) is None:
                raise PlacesError(404, "ticket not found")
            part, data, kind = _one_file(parts)
            ext, mime = FILE_KINDS[kind]
            name = f"{trip_id}-{secrets.token_hex(8)}.{ext}"
            try:
                self._write_file(name, data)
            except OSError:
                raise PlacesError(500, "couldn't store the attachment") from None
            try:
                res = self.store.update_ticket(trip_id, ticket_id, {
                    "file_name": name, "file_original": _display_name(part.filename, ext),
                    "file_mime": mime, "file_size": len(data)})
            except BaseException:
                self._remove_ticket_file(name)
                raise
            if res is None:
                self._remove_ticket_file(name)
                raise PlacesError(404, "ticket not found")
            old, _ = res
            if old.get("file_name") and old["file_name"] != name:
                self._remove_ticket_file(old["file_name"])
            return self._ticket_reply(trip_id, ticket_id, 201)
        except PlacesError as e:
            return e.status, {"error": e.message}
        except sqlite3.Error as e:
            return 500, {"error": f"trips database error: {type(e).__name__}"}

    def parse_ticket(self, parts: list[UploadPart],
                     extract: Callable[[bytes, str], str] | None = None) -> tuple[int, dict[str, Any]]:
        """POST /api/trips/parse-ticket: read a confirmation PDF or photo into ticket fields to prefill the form.

        Nothing is stored. The reply is `{"fields": {type, title, confirmation, starts_at, price, notes}, "matched"}`
        with only the fields that were found.
        """
        try:
            self._actor()
            _, data, kind = _one_file(parts)
            text = (extract or ticket_parse.extract_text)(data, kind)
            return 200, ticket_parse.parse_text(text)
        except PlacesError as e:
            return e.status, {"error": e.message}

    def delete_ticket_file(self, trip_id: int, ticket_id: int):
        self._actor()
        row = self.store.get_ticket(trip_id, ticket_id)
        if row is None:
            raise PlacesError(404, "ticket not found")
        if not row.get("file_name"):
            raise PlacesError(404, "this ticket has no attachment")
        res = self.store.update_ticket(trip_id, ticket_id, dict.fromkeys(FILE_COLUMNS))
        if res is None:
            raise PlacesError(404, "ticket not found")
        old, _ = res
        if old.get("file_name"):
            self._remove_ticket_file(old["file_name"])
        return self._ticket_reply(trip_id, ticket_id)

    def ticket_file(self, trip_id: int, ticket_id: int) -> tuple[int, Any]:
        """(200, (bytes, mime, download name, etag)) or (status, {error})."""
        try:
            self._guard(trip_id)
        except PlacesError as e:
            return e.status, {"error": e.message}
        row = self.store.get_ticket(trip_id, ticket_id)
        if row is None:
            return 404, {"error": "ticket not found"}
        path = self._file_path(row.get("file_name"))
        if not path or not os.path.isfile(path):
            return 404, {"error": "this ticket has no attachment"}
        try:
            with open(path, "rb") as fh:
                data = fh.read(MAX_FILE_BYTES + 1)
        except OSError:
            return 404, {"error": "attachment file is missing"}
        etag = '"' + str(row["file_name"]).split("-", 1)[-1].split(".", 1)[0] + '"'
        return 200, (data[:MAX_FILE_BYTES], str(row.get("file_mime") or "application/octet-stream"),
                     str(row.get("file_original") or "ticket"), etag)


def _one_file(parts: list[UploadPart]) -> tuple[UploadPart, bytes, str]:
    """The single uploaded file, its bytes and sniffed kind; or a PlacesError saying what's wrong with it."""
    files = [pt for pt in parts if pt.filename is not None or pt.name in ("file", "attachment")]
    files = [pt for pt in files if pt.data or pt.filename]
    if len(files) != 1:
        raise PlacesError(400, "attach exactly one file as a `file` part")
    data = files[0].data
    if not data:
        raise PlacesError(400, "file is empty")
    if len(data) > MAX_FILE_BYTES:
        raise PlacesError(413, f"attachments must be at most {MAX_FILE_BYTES // (1024 * 1024)} MB")
    kind = sniff_file(data)
    if kind is None:
        raise PlacesError(415, "attach a PDF, JPEG, PNG or WebP file")
    return files[0], data, kind


def content_disposition(name: str) -> str:
    """`inline` with an ASCII fallback and the UTF-8 name, so a PDF opens in the browser's viewer."""
    ascii_name = re.sub(r"[^A-Za-z0-9._ -]", "_", name)[:MAX_FILE_NAME] or "ticket"
    return f"inline; filename=\"{ascii_name}\"; filename*=UTF-8''{urllib.parse.quote(name, safe='')}"
