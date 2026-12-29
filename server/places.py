"""Shared Places Logbook for Ayush & Amrita: `/pc/api/places/*`.

One shared SQLite logbook (`~/.local/state/pc-control/places.db`, chmod 600, WAL, foreign keys on,
`PCAPI_PLACES_DB` overrides the path for tests). Both seeded users can read and write every place;
attribution comes from `auth_users.CURRENT_PRINCIPAL`:

- `added_by` defaults to the signed-in person. Only an admin may attribute a place to someone else.
- Ratings are per person (`rating_ayush`, `rating_amrita`). A member can only change their own
  rating; an admin may set either (`who` on `/rate`).

`POST /pc/api/places/resolve-url` turns a pasted Google Maps / Instagram link (or share text that
contains one) into a suggested place. Every outbound fetch is SSRF-safe: http(s) only, DNS resolved
up front, any non-public IP refused, the connection pinned to the vetted IP, redirects re-validated
hop by hop, short timeouts and capped bodies. A failed or blocked fetch never fails the add flow;
the response still carries the cleaned link and whatever could be parsed from the URL itself.

Instagram CDN thumbnail URLs expire within days, so a place's `thumbnail_url` is downloaded once
(same SSRF guards, images only, 3 MB cap) and served from `GET /pc/api/places/<id>/thumbnail`.

Photos the two of us upload (`/pc/api/places/<id>/photos*`) live in `places_photos/` next to the DB
(`PCAPI_PLACES_PHOTOS_DIR` overrides; dir 0700, files 0600). Every upload is decoded with Pillow, auto-oriented,
stripped of EXIF / XMP (after `DateTimeOriginal` is read into `taken_at`), and re-encoded as a <=1920 px WebP plus
a 600 px WebP thumbnail, so nothing the client sent is ever served back verbatim. A place's cover photo (the first
upload unless another is starred) wins over the scraped Instagram / Maps thumbnail.

`LogbookStore` and `SharedLogbook` hold what this logbook has in common with its sibling `movies.py`: the private
SQLite file, who is asking, per-person ratings, the board position and per-person comments.
"""

from __future__ import annotations

import hashlib
import io
import ipaddress
import json
import math
import os
import re
import secrets
import socket
import sqlite3
import ssl
import threading
import time
import urllib.parse
from collections import Counter
from contextlib import contextmanager
from typing import Any, Callable, Iterator

import link_preview as _lp

try:
    import auth_users as _auth_users_mod
except ImportError:  # pragma: no cover
    _auth_users_mod = None  # type: ignore[assignment]


# ---------------------------------------------------------------- vocabulary

PEOPLE: dict[str, str] = {"ayush": "Ayush", "amrita": "Amrita"}
STATUSES = ("want_to_go", "visited")
CATEGORIES: tuple[tuple[str, str], ...] = (
    ("cafe", "Cafe"),
    ("restaurant", "Restaurant"),
    ("bar", "Bar"),
    ("dessert", "Dessert"),
    ("street_food", "Street food"),
    ("other", "Other"),
)
CATEGORY_IDS = tuple(c for c, _ in CATEGORIES)
CATEGORY_LABELS = dict(CATEGORIES)
VERDICTS = ("loved", "good", "meh", "skip")
SORTS = ("recent", "rating", "visited", "name")
DEFAULT_CITY = "Bengaluru"
DEFAULT_CATEGORY = "other"
# Moved to the Activities scrapbook (activities.py). App builds before v2.39 still send them, so they save as "other".
RETIRED_CATEGORIES = ("activity", "trip")

MAX_NAME = 120
MAX_AREA = 80
MAX_URL = 2048
MAX_NOTES = 4000
MAX_ITEM_NAME = 120
MAX_ITEM_NOTE = 500
MAX_ITEMS_PER_PLACE = 200
MAX_COMMENT = 1000
MAX_COMMENTS = 500
MAX_CAPTION = 300
MAX_PHOTOS_PER_PLACE = 200
MAX_PHOTOS_PER_UPLOAD = 10
MAX_PHOTO_BYTES = 15 * 1024 * 1024
# Whole multipart body: ten full-size files plus form overhead.
MAX_UPLOAD_BODY = MAX_PHOTOS_PER_UPLOAD * MAX_PHOTO_BYTES + 1024 * 1024
MAX_PHOTO_PIXELS = 80_000_000
PHOTO_FULL_PX = 1920
PHOTO_THUMB_PX = 600

DEFAULT_DB_PATH = os.path.join(os.path.expanduser("~"), ".local", "state", "pc-control", "places.db")


def default_db_path() -> str:
    return (os.environ.get("PCAPI_PLACES_DB") or "").strip() or DEFAULT_DB_PATH


def default_photos_dir(db_path: str) -> str:
    """`PCAPI_PLACES_PHOTOS_DIR`, else `places_photos/` beside the DB (`~/.local/state/pc-control/places_photos`)."""
    env = (os.environ.get("PCAPI_PLACES_PHOTOS_DIR") or "").strip()
    return env or os.path.join(os.path.dirname(os.path.abspath(db_path)), "places_photos")


class PlacesError(Exception):
    def __init__(self, status: int, message: str) -> None:
        super().__init__(message)
        self.status = status
        self.message = message


# ---------------------------------------------------------------- store

SCHEMA = """
CREATE TABLE IF NOT EXISTS places (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  name TEXT NOT NULL,
  status TEXT NOT NULL DEFAULT 'want_to_go' CHECK (status IN ('want_to_go','visited')),
  category TEXT NOT NULL DEFAULT 'other',
  area TEXT,
  city TEXT,
  maps_url TEXT,
  instagram_url TEXT,
  thumbnail_url TEXT,
  thumb_file TEXT,
  notes TEXT,
  lat REAL,
  lng REAL,
  rating_ayush INTEGER CHECK (rating_ayush IS NULL OR rating_ayush BETWEEN 1 AND 5),
  rating_amrita INTEGER CHECK (rating_amrita IS NULL OR rating_amrita BETWEEN 1 AND 5),
  added_by TEXT NOT NULL CHECK (added_by IN ('ayush','amrita')),
  visited_at TEXT,
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_places_status ON places(status, updated_at);
CREATE INDEX IF NOT EXISTS idx_places_latest ON places(status, COALESCE(visited_at, '') DESC, updated_at DESC, id DESC);
CREATE TABLE IF NOT EXISTS place_items (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  place_id INTEGER NOT NULL REFERENCES places(id) ON DELETE CASCADE,
  name TEXT NOT NULL,
  verdict TEXT CHECK (verdict IS NULL OR verdict IN ('loved','good','meh','skip')),
  note TEXT,
  added_by TEXT NOT NULL CHECK (added_by IN ('ayush','amrita')),
  position INTEGER NOT NULL DEFAULT 0,
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_place_items_place ON place_items(place_id, position, id);
CREATE INDEX IF NOT EXISTS idx_place_items_loved ON place_items(place_id, position, id) WHERE verdict='loved';
CREATE TABLE IF NOT EXISTS place_photos (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  place_id INTEGER NOT NULL REFERENCES places(id) ON DELETE CASCADE,
  uploaded_by TEXT NOT NULL CHECK (uploaded_by IN ('ayush','amrita')),
  caption TEXT,
  item_id INTEGER REFERENCES place_items(id) ON DELETE SET NULL,
  is_cover INTEGER NOT NULL DEFAULT 0,
  position INTEGER NOT NULL DEFAULT 0,
  width INTEGER,
  height INTEGER,
  filename TEXT NOT NULL,
  thumb_filename TEXT NOT NULL,
  taken_at INTEGER,
  created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_place_photos_place ON place_photos(place_id, position, id);
CREATE INDEX IF NOT EXISTS idx_place_photos_item ON place_photos(item_id);
CREATE INDEX IF NOT EXISTS idx_place_photos_cover ON place_photos(place_id, is_cover DESC, position, id);
CREATE INDEX IF NOT EXISTS idx_place_photos_dish ON place_photos(item_id, is_cover DESC, position, id)
  WHERE item_id IS NOT NULL;
CREATE TABLE IF NOT EXISTS place_comments (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  place_id INTEGER NOT NULL REFERENCES places(id) ON DELETE CASCADE,
  body TEXT NOT NULL,
  added_by TEXT NOT NULL CHECK (added_by IN ('ayush','amrita')),
  created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_place_comments_place ON place_comments(place_id, id);
"""

# Idempotent column additions for logbooks created before the column existed: (table, column, DDL).
MIGRATIONS: tuple[tuple[str, str, str], ...] = (
    ("places", "pinned", "ALTER TABLE places ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0"),
    ("places", "board_x", "ALTER TABLE places ADD COLUMN board_x REAL"),
    ("places", "board_y", "ALTER TABLE places ADD COLUMN board_y REAL"),
)

PLACE_COLUMNS = (
    "name", "status", "category", "area", "city", "maps_url", "instagram_url", "thumbnail_url",
    "thumb_file", "notes", "lat", "lng", "rating_ayush", "rating_amrita", "added_by", "visited_at", "pinned",
    "board_x", "board_y",
)
# Canvas-only columns: moving a card on the board is layout, not an edit, so it doesn't bump `updated_at`.
BOARD_COLUMNS = frozenset(("board_x", "board_y"))
BOARD_LIMIT = 50_000.0
ITEM_COLUMNS = ("name", "verdict", "note")
PHOTO_COLUMNS = ("caption", "position")


class LogbookStore:
    """Private (0600) WAL SQLite file shared by both people, with comments on every entry.

    Thread-safe. Callers pass already-validated column values.
    """

    SCHEMA = ""
    MIGRATIONS: tuple[tuple[str, str, str], ...] = ()
    TABLE = ""    # the main table; its child tables are `<ENTRY>_comments` etc. with an `<ENTRY>_id` column
    ENTRY = ""
    CHILDREN: tuple[tuple[str, str], ...] = ()  # suffix, order within an entry

    def __init__(self, path: str, clock: Callable[[], float] = time.time) -> None:
        self.path = path
        self._clock = clock
        parent = os.path.dirname(os.path.abspath(self.path))
        os.makedirs(parent, mode=0o700, exist_ok=True)
        if not os.path.exists(self.path):
            os.close(os.open(self.path, os.O_CREAT | os.O_WRONLY, 0o600))
        self._lock = threading.RLock()
        self._conn = sqlite3.connect(self.path, check_same_thread=False, timeout=10)
        self._conn.row_factory = sqlite3.Row
        self._conn.execute("PRAGMA journal_mode=WAL")
        self._conn.execute("PRAGMA foreign_keys=ON")
        self._conn.executescript(self.SCHEMA)
        self._migrate()
        self._conn.commit()
        try:
            os.chmod(self.path, 0o600)
        except OSError:
            pass

    def _migrate(self) -> None:
        for table, column, ddl in self.MIGRATIONS:
            cols = {str(r["name"]) for r in self._conn.execute(f"PRAGMA table_info({table})").fetchall()}
            if column not in cols:
                self._conn.execute(ddl)

    def _now(self) -> int:
        return int(self._clock())

    @contextmanager
    def tx(self) -> Iterator[sqlite3.Connection]:
        with self._lock:
            try:
                yield self._conn
                self._conn.commit()
            except BaseException:
                self._conn.rollback()
                raise

    def close(self) -> None:
        with self._lock:
            self._conn.close()

    def parent(self, entry_id: int) -> dict[str, Any] | None:
        """Validation and thumbnail reads only need the parent, never its nested collections."""
        with self._lock:
            row = self._conn.execute(f"SELECT * FROM {self.TABLE} WHERE id=?", (entry_id,)).fetchone()
        return dict(row) if row else None

    def _entries(self, entry_id: int | None = None) -> list[dict[str, Any]]:
        """Stream each table once. A full board needs neither an IN list nor a join product."""
        key = f"{self.ENTRY}_id"
        args = () if entry_id is None else (entry_id,)
        with self._lock:
            where = " WHERE id=?" if args else ""
            rows = {r["id"]: dict(r) for r in self._conn.execute(f"SELECT * FROM {self.TABLE}{where}", args)}
            if not rows:
                return []
            where = f" WHERE {key}=?" if args else ""
            for suffix, order in self.CHILDREN:
                for row in rows.values():
                    row[suffix] = []
                sql = f"SELECT * FROM {self.ENTRY}_{suffix}{where} ORDER BY {key}, {order}"
                for child in self._conn.execute(sql, args):
                    parent = rows.get(child[key])
                    if parent is not None:
                        parent[suffix].append(dict(child))
        return list(rows.values())

    def list_all(self) -> list[dict[str, Any]]:
        return self._entries()

    def _exists(self, conn: sqlite3.Connection, entry_id: int) -> bool:
        return conn.execute(f"SELECT 1 FROM {self.TABLE} WHERE id=?", (entry_id,)).fetchone() is not None

    def _touch(self, conn: sqlite3.Connection, entry_id: int, now: int) -> None:
        conn.execute(f"UPDATE {self.TABLE} SET updated_at=? WHERE id=?", (now, entry_id))

    def _add_child(self, table: str, entry_id: int, fields: dict[str, Any], limit: int, noun: str) -> dict[str, Any] | None:
        """Append one row to a child table; None when the parent entry is gone."""
        now = self._now()
        key = f"{self.ENTRY}_id"
        with self.tx() as c:
            if not self._exists(c, entry_id):
                return None
            if int(c.execute(f"SELECT COUNT(*) FROM {table} WHERE {key}=?", (entry_id,)).fetchone()[0]) >= limit:
                raise PlacesError(409, f"At most {limit} {noun} can be saved here")
            cur = c.execute(
                f"INSERT INTO {table} ({key}, {', '.join(fields)}, created_at) VALUES (?, {'?, ' * len(fields)}?)",
                [entry_id, *fields.values(), now],
            )
            self._touch(c, entry_id, now)
            row = c.execute(f"SELECT * FROM {table} WHERE id=?", (int(cur.lastrowid),)).fetchone()
        return dict(row)

    def _delete_child(self, table: str, entry_id: int, child_id: int) -> bool:
        with self.tx() as c:
            cur = c.execute(f"DELETE FROM {table} WHERE id=? AND {self.ENTRY}_id=?", (child_id, entry_id))
            if cur.rowcount:
                self._touch(c, entry_id, self._now())
            return bool(cur.rowcount)

    # ------------------------------------------------------------ comments

    def add_comment(self, entry_id: int, body: str, added_by: str) -> dict[str, Any] | None:
        return self._add_child(f"{self.ENTRY}_comments", entry_id, {"body": body, "added_by": added_by},
                               MAX_COMMENTS, "comments")

    def get_comment(self, entry_id: int, comment_id: int) -> dict[str, Any] | None:
        with self._lock:
            row = self._conn.execute(
                f"SELECT * FROM {self.ENTRY}_comments WHERE id=? AND {self.ENTRY}_id=?", (comment_id, entry_id)
            ).fetchone()
        return dict(row) if row else None

    def delete_comment(self, entry_id: int, comment_id: int) -> bool:
        return self._delete_child(f"{self.ENTRY}_comments", entry_id, comment_id)


class PhotoStore(LogbookStore):
    """A logbook whose entries also carry photos: `<ENTRY>_photos` rows plus private files in `photos_dir`."""

    PHOTO_EXTRA: tuple[str, ...] = ()  # columns only this logbook's photo table has
    photos_dir: str

    @property
    def _photos(self) -> str:
        return f"{self.ENTRY}_photos"

    @property
    def _key(self) -> str:
        return f"{self.ENTRY}_id"

    def photo_rows(self, entry_id: int) -> list[dict[str, Any]] | None:
        with self._lock:
            if not self._exists(self._conn, entry_id):
                return None
            # Resolve dish names in the same query, without reading comments or unrelated dishes.
            columns, join = "ph.*", ""
            if "item_id" in self.PHOTO_EXTRA:
                columns += ", i.name AS item_name"
                join = "LEFT JOIN place_items i ON i.id=ph.item_id AND i.place_id=ph.place_id"
            return [dict(r) for r in self._conn.execute(
                f"SELECT {columns} FROM {self._photos} ph {join} WHERE ph.{self._key}=? ORDER BY ph.position, ph.id",
                (entry_id,))]

    def get_photo(self, entry_id: int, photo_id: int) -> dict[str, Any] | None:
        with self._lock:
            row = self._conn.execute(
                f"SELECT * FROM {self._photos} WHERE id=? AND {self._key}=?", (photo_id, entry_id)
            ).fetchone()
        return dict(row) if row else None

    def add_photos(self, entry_id: int, photos: list[dict[str, Any]]) -> list[dict[str, Any]] | None:
        """Insert already-written photo files. The first photo on an entry without a cover becomes the cover."""
        now = self._now()
        with self.tx() as c:
            if not self._exists(c, entry_id):
                return None
            n, max_pos, covers = c.execute(
                "SELECT COUNT(*), COALESCE(MAX(position), -1), COALESCE(SUM(is_cover), 0) "
                f"FROM {self._photos} WHERE {self._key}=?", (entry_id,)
            ).fetchone()
            if int(n) + len(photos) > MAX_PHOTOS_PER_PLACE:
                raise PlacesError(409, f"At most {MAX_PHOTOS_PER_PLACE} photos can be saved here")
            need_cover = int(covers) == 0
            ids = []
            for i, ph in enumerate(photos):
                row = {
                    self._key: entry_id, "uploaded_by": ph["uploaded_by"], "caption": ph.get("caption"),
                    "is_cover": 1 if (need_cover and i == 0) else 0, "position": int(max_pos) + 1 + i,
                    "width": ph.get("width"), "height": ph.get("height"), "filename": ph["filename"],
                    "thumb_filename": ph["thumb_filename"], "taken_at": ph.get("taken_at"), "created_at": now,
                    **{k: ph.get(k) for k in self.PHOTO_EXTRA},
                }
                cur = c.execute(
                    f"INSERT INTO {self._photos} ({', '.join(row)}) VALUES ({', '.join('?' * len(row))})", list(row.values()))
                ids.append(int(cur.lastrowid))
            self._touch(c, entry_id, now)
            marks = ",".join("?" * len(ids))
            rows = c.execute(f"SELECT * FROM {self._photos} WHERE id IN ({marks}) ORDER BY position, id", ids).fetchall()
        return [dict(r) for r in rows]

    def _promote_cover(self, c: sqlite3.Connection, entry_id: int, exclude: int | None = None) -> None:
        nxt = c.execute(
            f"SELECT id FROM {self._photos} WHERE {self._key}=? AND id IS NOT ? ORDER BY position, id LIMIT 1",
            (entry_id, exclude),
        ).fetchone()
        if nxt is not None:
            c.execute(f"UPDATE {self._photos} SET is_cover=(id=?) WHERE {self._key}=?", (int(nxt["id"]), entry_id))

    def update_photo(self, entry_id: int, photo_id: int, fields: dict[str, Any]) -> dict[str, Any] | None:
        cols = [k for k in (*PHOTO_COLUMNS, *self.PHOTO_EXTRA) if k in fields]
        with self.tx() as c:
            row = c.execute(f"SELECT * FROM {self._photos} WHERE id=? AND {self._key}=?", (photo_id, entry_id)).fetchone()
            if row is None:
                return None
            if cols:
                c.execute(
                    f"UPDATE {self._photos} SET {', '.join(f'{k}=?' for k in cols)} WHERE id=?",
                    [fields[k] for k in cols] + [photo_id],
                )
            if "is_cover" in fields:
                if fields["is_cover"]:
                    c.execute(f"UPDATE {self._photos} SET is_cover=(id=?) WHERE {self._key}=?", (photo_id, entry_id))
                elif int(row["is_cover"]):
                    # Un-starring the cover hands it to the next photo; a lone photo stays the cover.
                    self._promote_cover(c, entry_id, exclude=photo_id)
            self._touch(c, entry_id, self._now())
            out = c.execute(f"SELECT * FROM {self._photos} WHERE id=?", (photo_id,)).fetchone()
        return dict(out)

    def delete_photo(self, entry_id: int, photo_id: int) -> dict[str, Any] | None:
        with self.tx() as c:
            row = c.execute(f"SELECT * FROM {self._photos} WHERE id=? AND {self._key}=?", (photo_id, entry_id)).fetchone()
            if row is None:
                return None
            c.execute(f"DELETE FROM {self._photos} WHERE id=?", (photo_id,))
            if int(row["is_cover"]):
                self._promote_cover(c, entry_id)
            self._touch(c, entry_id, self._now())
        return dict(row)


class PlacesStore(PhotoStore):
    SCHEMA = SCHEMA
    MIGRATIONS = MIGRATIONS
    TABLE = "places"
    ENTRY = "place"
    CHILDREN = (("items", "position, id"), ("photos", "position, id"), ("comments", "id"))
    PHOTO_EXTRA = ("item_id",)

    def __init__(
        self,
        db_path: str | None = None,
        clock: Callable[[], float] = time.time,
        photos_dir: str | None = None,
    ) -> None:
        super().__init__(db_path or default_db_path(), clock)
        self.photos_dir = photos_dir or default_photos_dir(self.path)

    @property
    def thumbs_dir(self) -> str:
        return os.path.join(os.path.dirname(os.path.abspath(self.path)), "places-thumbs")

    # ------------------------------------------------------------ places

    def get(self, place_id: int) -> dict[str, Any] | None:
        return next(iter(self._entries(place_id)), None)

    def create(self, fields: dict[str, Any], items: list[dict[str, Any]] | None = None) -> dict[str, Any]:
        now = self._now()
        cols = [c for c in PLACE_COLUMNS if c in fields]
        with self.tx() as c:
            cur = c.execute(
                f"INSERT INTO places ({', '.join(cols)}, created_at, updated_at) "
                f"VALUES ({', '.join('?' * len(cols))}, ?, ?)",
                [fields[k] for k in cols] + [now, now],
            )
            pid = int(cur.lastrowid)
            for pos, it in enumerate(items or []):
                c.execute(
                    "INSERT INTO place_items (place_id, name, verdict, note, added_by, position, created_at, updated_at) "
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                    (pid, it["name"], it.get("verdict"), it.get("note"), it["added_by"], pos, now, now),
                )
        return self.get(pid) or {}

    def update(self, place_id: int, fields: dict[str, Any]) -> dict[str, Any] | None:
        cols = [c for c in PLACE_COLUMNS if c in fields]
        with self.tx() as c:
            if c.execute("SELECT 1 FROM places WHERE id=?", (place_id,)).fetchone() is None:
                return None
            sets = [f"{k}=?" for k in cols]
            vals: list[Any] = [fields[k] for k in cols]
            if not cols or any(k not in BOARD_COLUMNS for k in cols):
                sets.append("updated_at=?")
                vals.append(self._now())
            c.execute(f"UPDATE places SET {', '.join(sets)} WHERE id=?", vals + [place_id])
        return self.get(place_id)

    def delete(self, place_id: int) -> dict[str, Any] | None:
        with self.tx() as c:
            row = c.execute("SELECT * FROM places WHERE id=?", (place_id,)).fetchone()
            if row is None:
                return None
            out = dict(row)
            out["photos"] = [dict(r) for r in c.execute(
                "SELECT * FROM place_photos WHERE place_id=? ORDER BY position, id", (place_id,))]
            c.execute("DELETE FROM places WHERE id=?", (place_id,))
        return out

    # ------------------------------------------------------------ items

    def add_item(self, place_id: int, fields: dict[str, Any]) -> dict[str, Any] | None:
        now = self._now()
        with self.tx() as c:
            if c.execute("SELECT 1 FROM places WHERE id=?", (place_id,)).fetchone() is None:
                return None
            n, max_pos = c.execute(
                "SELECT COUNT(*), COALESCE(MAX(position), -1) FROM place_items WHERE place_id=?", (place_id,)
            ).fetchone()
            if int(n) >= MAX_ITEMS_PER_PLACE:
                raise PlacesError(409, f"A place can hold at most {MAX_ITEMS_PER_PLACE} items")
            cur = c.execute(
                "INSERT INTO place_items (place_id, name, verdict, note, added_by, position, created_at, updated_at) "
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                (place_id, fields["name"], fields.get("verdict"), fields.get("note"), fields["added_by"],
                 int(max_pos) + 1, now, now),
            )
            iid = int(cur.lastrowid)
            c.execute("UPDATE places SET updated_at=? WHERE id=?", (now, place_id))
            row = c.execute("SELECT * FROM place_items WHERE id=?", (iid,)).fetchone()
        return dict(row)

    def update_item(self, place_id: int, item_id: int, fields: dict[str, Any]) -> dict[str, Any] | None:
        now = self._now()
        cols = [c for c in ITEM_COLUMNS if c in fields]
        with self.tx() as c:
            if c.execute("SELECT 1 FROM place_items WHERE id=? AND place_id=?", (item_id, place_id)).fetchone() is None:
                return None
            sets = ", ".join(f"{k}=?" for k in cols)
            c.execute(
                f"UPDATE place_items SET {sets + ', ' if sets else ''}updated_at=? WHERE id=? AND place_id=?",
                [fields[k] for k in cols] + [now, item_id, place_id],
            )
            c.execute("UPDATE places SET updated_at=? WHERE id=?", (now, place_id))
            row = c.execute("SELECT * FROM place_items WHERE id=?", (item_id,)).fetchone()
        return dict(row)

    def delete_item(self, place_id: int, item_id: int) -> bool:
        with self.tx() as c:
            cur = c.execute("DELETE FROM place_items WHERE id=? AND place_id=?", (item_id, place_id))
            if cur.rowcount:
                c.execute("UPDATE places SET updated_at=? WHERE id=?", (self._now(), place_id))
            return bool(cur.rowcount)

    def item_belongs(self, place_id: int, item_id: int) -> bool:
        with self._lock:
            return self._conn.execute(
                "SELECT 1 FROM place_items WHERE id=? AND place_id=?", (item_id, place_id)
            ).fetchone() is not None

    def loved_items(self) -> list[dict[str, Any]]:
        """Every `loved` item with its place and the best photo: one tagged with the dish, else the cover."""
        with self._lock:
            rows = self._conn.execute(
                """
                SELECT i.*, p.name AS place_name, p.area AS place_area, p.city AS place_city,
                       p.category AS place_category, p.status AS place_status, p.visited_at AS place_visited_at,
                       p.maps_url AS place_maps_url, p.instagram_url AS place_instagram_url,
                       p.thumb_file AS place_thumb_file, p.thumbnail_url AS place_thumbnail_url,
                       p.rating_ayush AS place_rating_ayush, p.rating_amrita AS place_rating_amrita,
                       (SELECT ph.id FROM place_photos ph WHERE ph.item_id = i.id
                          ORDER BY ph.is_cover DESC, ph.position, ph.id LIMIT 1) AS dish_photo_id,
                       (SELECT ph.id FROM place_photos ph WHERE ph.place_id = p.id AND ph.is_cover = 1
                          ORDER BY ph.position, ph.id LIMIT 1) AS cover_photo_id
                FROM place_items i JOIN places p ON p.id = i.place_id
                WHERE i.verdict = 'loved'
                ORDER BY COALESCE(p.visited_at, '') DESC, p.id DESC, i.position, i.id
                """
            ).fetchall()
        return [dict(r) for r in rows]


# ---------------------------------------------------------------- field validation


def _clean_str(raw: Any, field: str, limit: int, *, required: bool = False, multiline: bool = False) -> str | None:
    if raw is None:
        if required:
            raise PlacesError(400, f"{field} is required")
        return None
    if not isinstance(raw, (str, int, float)) or isinstance(raw, bool):
        raise PlacesError(400, f"{field} must be a string")
    s = str(raw).replace("\x00", "")
    s = s.replace("\r\n", "\n").strip() if multiline else re.sub(r"\s+", " ", s).strip()
    if not s:
        if required:
            raise PlacesError(400, f"{field} is required")
        return None
    if len(s) > limit:
        raise PlacesError(400, f"{field} must be at most {limit} characters")
    return s


def _clean_url(raw: Any, field: str) -> str | None:
    s = _clean_str(raw, field, MAX_URL)
    if s is None:
        return None
    if not re.match(r"^https?://", s, re.IGNORECASE):
        if re.match(r"^[a-z0-9.-]+\.[a-z]{2,}(/|$)", s, re.IGNORECASE):
            s = "https://" + s
        else:
            raise PlacesError(400, f"{field} must be an http(s) URL")
    parts = urllib.parse.urlsplit(s)
    if parts.scheme.lower() not in ("http", "https") or not parts.hostname or parts.username or parts.password:
        raise PlacesError(400, f"{field} must be an http(s) URL")
    return s


def _clean_rating(raw: Any, field: str) -> int | None:
    if raw is None or raw == "" or raw == 0:
        return None
    if isinstance(raw, bool):
        raise PlacesError(400, f"{field} must be 1-5 or null")
    try:
        f = float(raw)
    except (TypeError, ValueError):
        raise PlacesError(400, f"{field} must be 1-5 or null") from None
    if not f.is_integer() or not 1 <= int(f) <= 5:
        raise PlacesError(400, f"{field} must be 1-5 or null")
    return int(f)


def _clean_coord(raw: Any, field: str, bound: float) -> float | None:
    if raw is None or raw == "":
        return None
    if isinstance(raw, bool):
        raise PlacesError(400, f"{field} must be a number")
    try:
        v = float(raw)
    except (TypeError, ValueError):
        raise PlacesError(400, f"{field} must be a number") from None
    if v != v or abs(v) > bound:
        raise PlacesError(400, f"{field} is out of range")
    return round(v, 7)


def _clean_board(raw: Any, field: str) -> float | None:
    """A canvas coordinate: a finite JSON number in [-BOARD_LIMIT, BOARD_LIMIT], or null (auto-layout)."""
    if raw is None:
        return None
    if isinstance(raw, bool) or not isinstance(raw, (int, float)):
        raise PlacesError(400, f"{field} must be a number or null")
    v = float(raw)
    if not math.isfinite(v):
        raise PlacesError(400, f"{field} must be a finite number")
    if abs(v) > BOARD_LIMIT:
        raise PlacesError(400, f"{field} must be between {-int(BOARD_LIMIT)} and {int(BOARD_LIMIT)}")
    return round(v, 1)


def _clean_date(raw: Any, field: str = "visited_at") -> str | None:
    if raw is None or raw == "":
        return None
    if not isinstance(raw, str):
        raise PlacesError(400, f"{field} must be a YYYY-MM-DD date")
    m = re.match(r"^\s*(\d{4})-(\d{2})-(\d{2})", raw)
    if not m:
        raise PlacesError(400, f"{field} must be a YYYY-MM-DD date")
    y, mo, d = (int(g) for g in m.groups())
    try:
        time.strptime(f"{y:04d}-{mo:02d}-{d:02d}", "%Y-%m-%d")
    except ValueError:
        raise PlacesError(400, f"{field} must be a valid date") from None
    if y < 1990 or y > 2200:
        raise PlacesError(400, f"{field} is out of range")
    return f"{y:04d}-{mo:02d}-{d:02d}"


def _clean_choice(raw: Any, field: str, choices: tuple[str, ...], *, allow_null: bool = False) -> str | None:
    if raw is None or raw == "":
        if allow_null:
            return None
        raise PlacesError(400, f"{field} is required")
    v = str(raw).strip().lower().replace("-", "_").replace(" ", "_")
    if v not in choices:
        raise PlacesError(400, f"{field} must be one of: {', '.join(choices)}")
    return v


def _clean_category(raw: Any) -> str:
    if raw is None or raw == "":
        return DEFAULT_CATEGORY
    v = str(raw).strip().lower().replace("-", "_").replace(" ", "_")
    aliases = {"café": "cafe", "coffee": "cafe", "pub": "bar", "brewery": "bar", "desserts": "dessert",
               "bakery": "dessert", "streetfood": "street_food", "street": "street_food", "food": "restaurant",
               "restaurants": "restaurant", "activities": "other", "travel": "other",
               **dict.fromkeys(RETIRED_CATEGORIES, DEFAULT_CATEGORY)}
    v = aliases.get(v, v)
    if v not in CATEGORY_IDS:
        raise PlacesError(400, f"category must be one of: {', '.join(CATEGORY_IDS)}")
    return v


def _clean_bool(raw: Any, field: str) -> bool:
    if isinstance(raw, bool):
        return raw
    if raw in (0, 1):
        return bool(raw)
    if isinstance(raw, str) and raw.strip().lower() in ("true", "false", "1", "0", "yes", "no"):
        return raw.strip().lower() in ("true", "1", "yes")
    raise PlacesError(400, f"{field} must be true or false")


def _int_id(raw: str) -> int:
    try:
        v = int(raw)
    except (TypeError, ValueError):
        raise PlacesError(404, "place not found") from None
    if v <= 0 or v > 2**62:
        raise PlacesError(404, "place not found")
    return v


def clean_instagram_url(url: str) -> str:
    """`https://www.instagram.com/reel/ABC/?igsh=..` → `https://www.instagram.com/reel/ABC/`."""
    try:
        parts = urllib.parse.urlsplit(url.strip())
    except ValueError:
        return url
    host = (parts.hostname or "").lower()
    if not _is_instagram_host(host):
        return url
    segs = [s for s in parts.path.split("/") if s]
    for i, s in enumerate(segs):
        if s.lower() in ("reel", "reels", "p", "tv") and i + 1 < len(segs):
            kind = "reel" if s.lower() in ("reel", "reels") else s.lower()
            return f"https://www.instagram.com/{kind}/{segs[i + 1]}/"
    if host == "instagr.am" and len(segs) >= 2:
        return f"https://www.instagram.com/{segs[0]}/{segs[1]}/"
    clean_path = "/" + "/".join(segs) + ("/" if segs else "")
    return f"https://www.instagram.com{clean_path}"


def _today(clock: Callable[[], float]) -> str:
    return time.strftime("%Y-%m-%d", time.localtime(clock()))


# ---------------------------------------------------------------- presentation


def _rating_avg(a: int | None, b: int | None) -> float | None:
    if a is None or b is None:
        return None
    return round((a + b) / 2.0, 1)


def present_item(row: dict[str, Any]) -> dict[str, Any]:
    who = str(row.get("added_by") or "ayush")
    return {
        "id": int(row["id"]),
        "name": row["name"],
        "verdict": row.get("verdict"),
        "note": row.get("note"),
        "added_by": who,
        "added_by_name": PEOPLE.get(who, who.title()),
        "position": int(row.get("position") or 0),
        "created_at": int(row.get("created_at") or 0),
        "updated_at": int(row.get("updated_at") or 0),
    }


def present_comment(row: dict[str, Any]) -> dict[str, Any]:
    who = str(row.get("added_by") or "ayush")
    return {
        "id": int(row["id"]),
        "body": row["body"],
        "added_by": who,
        "added_by_name": PEOPLE.get(who, who.title()),
        "created_at": int(row.get("created_at") or 0),
    }


def photo_urls(entry_id: int, photo_id: int, board: str = "places") -> tuple[str, str]:
    base = f"/pc/api/{board}/{int(entry_id)}/photos/{int(photo_id)}"
    return base, base + "?thumb=1"


def _cached_thumb_url(place_id: int, thumb_file: Any) -> str | None:
    if not thumb_file:
        return None
    ver = os.path.splitext(str(thumb_file))[0].rsplit("-", 1)[-1][:12]
    return f"/pc/api/places/{int(place_id)}/thumbnail?v={ver}"


def present_photo(row: dict[str, Any], board: str = "places", key: str = "place_id") -> dict[str, Any]:
    who = str(row.get("uploaded_by") or "ayush")
    url, thumb_url = photo_urls(int(row[key]), int(row["id"]), board)
    return {
        "id": int(row["id"]),
        key: int(row[key]),
        "url": url,
        "thumb_url": thumb_url,
        "uploaded_by": who,
        "uploaded_by_name": PEOPLE.get(who, who.title()),
        "caption": row.get("caption"),
        "is_cover": bool(row.get("is_cover")),
        "position": int(row.get("position") or 0),
        "width": row.get("width"),
        "height": row.get("height"),
        "taken_at": row.get("taken_at"),
        "created_at": int(row.get("created_at") or 0),
    }


def _present_place_photo(row: dict[str, Any], item_names: dict[int, str]) -> dict[str, Any]:
    item_id = row.get("item_id")
    return {
        **present_photo(row),
        "item_id": int(item_id) if item_id is not None else None,
        "item_name": item_names.get(int(item_id)) if item_id is not None else None,
    }


def present_place(row: dict[str, Any]) -> dict[str, Any]:
    who = str(row.get("added_by") or "ayush")
    pid = int(row["id"])
    thumb = _cached_thumb_url(pid, row.get("thumb_file"))
    ra, rb = row.get("rating_ayush"), row.get("rating_amrita")
    cat = row.get("category") or DEFAULT_CATEGORY
    items = [present_item(i) for i in row.get("items") or []]
    names = {i["id"]: i["name"] for i in items}
    photos = [_present_place_photo(ph, names) for ph in row.get("photos") or []]
    cover = next((ph for ph in photos if ph["is_cover"]), photos[0] if photos else None)
    remote_cover = thumb or row.get("thumbnail_url")
    best = next((i["name"] for i in items if i["verdict"] == "loved"), None)
    return {
        "id": pid,
        "name": row["name"],
        "status": row["status"],
        "category": cat,
        "category_label": CATEGORY_LABELS.get(cat, cat.title()),
        "area": row.get("area"),
        "city": row.get("city") or DEFAULT_CITY,
        "maps_url": row.get("maps_url"),
        "instagram_url": row.get("instagram_url"),
        "thumbnail_url": row.get("thumbnail_url"),
        "thumbnail": thumb,
        "notes": row.get("notes"),
        "lat": row.get("lat"),
        "lng": row.get("lng"),
        "rating_ayush": ra,
        "rating_amrita": rb,
        "rating_avg": _rating_avg(ra, rb),
        "added_by": who,
        "added_by_name": PEOPLE.get(who, who.title()),
        "visited_at": row.get("visited_at"),
        "created_at": int(row.get("created_at") or 0),
        "updated_at": int(row.get("updated_at") or 0),
        "pinned": bool(row.get("pinned")),
        "board_x": row.get("board_x"),
        "board_y": row.get("board_y"),
        "items": items,
        "photos": photos,
        "photo_count": len(photos),
        "comments": [present_comment(c) for c in row.get("comments") or []],
        "cover_photo_id": cover["id"] if cover else None,
        # Our own cover photo always wins over the scraped Instagram / Maps thumbnail.
        "cover_url": cover["url"] if cover else remote_cover,
        "cover_thumb_url": cover["thumb_url"] if cover else remote_cover,
        "cover_source": "photo" if cover else ("thumbnail" if remote_cover else None),
        "best_dish": best,
    }


def present_loved(row: dict[str, Any]) -> dict[str, Any]:
    """One `Order Again` card: a loved dish plus where / when we had it and the best picture of it."""
    pid = int(row["place_id"])
    item = present_item(row)
    photo_id = row.get("dish_photo_id") or row.get("cover_photo_id")
    if photo_id:
        photo_url, photo_thumb = photo_urls(pid, int(photo_id))
        source = "dish" if row.get("dish_photo_id") else "cover"
    else:
        photo_url = photo_thumb = _cached_thumb_url(pid, row.get("place_thumb_file")) or row.get("place_thumbnail_url")
        source = "thumbnail" if photo_url else None
    cat = row.get("place_category") or DEFAULT_CATEGORY
    return {
        "key": f"{pid}:{item['id']}",
        "item_id": item["id"],
        "name": item["name"],
        "note": item["note"],
        "loved_by": item["added_by"],
        "loved_by_name": item["added_by_name"],
        "item": item,
        "place_id": pid,
        "place_name": row.get("place_name"),
        "area": row.get("place_area"),
        "city": row.get("place_city") or DEFAULT_CITY,
        "category": cat,
        "category_label": CATEGORY_LABELS.get(cat, cat.title()),
        "status": row.get("place_status"),
        "visited_at": row.get("place_visited_at"),
        "maps_url": row.get("place_maps_url"),
        "instagram_url": row.get("place_instagram_url"),
        "rating_ayush": row.get("place_rating_ayush"),
        "rating_amrita": row.get("place_rating_amrita"),
        "rating_avg": _rating_avg(row.get("place_rating_ayush"), row.get("place_rating_amrita")),
        "photo_id": int(photo_id) if photo_id else None,
        "photo_url": photo_url,
        "photo_thumb_url": photo_thumb,
        "photo_source": source,
    }


def _matching(rows: list[dict[str, Any]], want: dict[str, str], skip: str = "") -> list[dict[str, Any]]:
    """A facet counts matches ignoring its own filter. Reuse the result for inactive filters."""
    active = [(k, v) for k, v in want.items() if v and k != skip]
    if not active:
        return rows.copy()  # sorted in place by the caller
    return [p for p in rows if all(p[k] == v for k, v in active)]


def _facet(rows: list[dict[str, Any]], key: str, options: tuple[tuple[str, str], ...]) -> list[dict[str, Any]]:
    counts = Counter(row[key] for row in rows)
    return [{"id": k, "label": label, "count": counts[k]} for k, label in options]


def _sort_score(p: dict[str, Any]) -> float:
    ra, rb = p.get("rating_ayush"), p.get("rating_amrita")
    vals = [v for v in (ra, rb) if v is not None]
    return sum(vals) / len(vals) if vals else -1.0


# ---------------------------------------------------------------- photo uploads

try:  # Pillow is a system package on the PC; without it uploads answer 503 instead of storing raw bytes.
    from PIL import Image, ImageOps  # type: ignore[import-not-found]
except ImportError:  # pragma: no cover
    Image = None  # type: ignore[assignment]
    ImageOps = None  # type: ignore[assignment]

_HEIF_READY: bool | None = None
HEIF_BRANDS = frozenset({b"heic", b"heix", b"hevc", b"hevx", b"heim", b"heis", b"hevm", b"hevs", b"mif1", b"msf1"})
_EXIF_IFD = 0x8769
_TAG_DATETIME_ORIGINAL = 36867
_TAG_OFFSET_ORIGINAL = 36881
_TAG_DATETIME = 306


def _heif_ready() -> bool:
    global _HEIF_READY
    if _HEIF_READY is None:
        try:
            import pillow_heif  # type: ignore[import-not-found]

            pillow_heif.register_heif_opener()
            _HEIF_READY = True
        except Exception:
            _HEIF_READY = False
    return _HEIF_READY


def sniff_image(data: bytes) -> str | None:
    """Magic-byte check: 'jpeg' | 'png' | 'webp' | 'heic' | None."""
    if data[:3] == b"\xff\xd8\xff":
        return "jpeg"
    if data[:8] == b"\x89PNG\r\n\x1a\n":
        return "png"
    if data[:4] == b"RIFF" and data[8:12] == b"WEBP":
        return "webp"
    if data[4:8] == b"ftyp" and data[8:12] in HEIF_BRANDS:
        return "heic"
    return None


def _exif_taken_at(exif: Any) -> int | None:
    """`DateTimeOriginal` (+ `OffsetTimeOriginal` when present) → epoch seconds."""
    try:
        sub = exif.get_ifd(_EXIF_IFD) or {}
    except Exception:
        sub = {}
    raw = sub.get(_TAG_DATETIME_ORIGINAL) or exif.get(_TAG_DATETIME)
    if isinstance(raw, bytes):
        raw = raw.decode("ascii", "ignore")
    if not isinstance(raw, str):
        return None
    m = re.match(r"^\s*(\d{4})[:-](\d{2})[:-](\d{2})[ T](\d{2}):(\d{2}):(\d{2})", raw)
    if not m:
        return None
    y, mo, d, hh, mi, ss = (int(g) for g in m.groups())
    if not (1990 <= y <= 2200 and 1 <= mo <= 12 and 1 <= d <= 31 and hh < 24 and mi < 60 and ss < 61):
        return None
    off = sub.get(_TAG_OFFSET_ORIGINAL)
    if isinstance(off, bytes):
        off = off.decode("ascii", "ignore")
    try:
        import calendar

        mo_off = re.match(r"^([+-])(\d{2}):(\d{2})$", off.strip()) if isinstance(off, str) else None
        if mo_off:
            sign = 1 if mo_off.group(1) == "+" else -1
            delta = sign * (int(mo_off.group(2)) * 3600 + int(mo_off.group(3)) * 60)
            return int(calendar.timegm((y, mo, d, hh, mi, ss, 0, 0, 0))) - delta
        return int(time.mktime((y, mo, d, hh, mi, ss, 0, 0, -1)))
    except (OverflowError, ValueError):
        return None


def _encode_webp(img: Any, max_px: int, quality: int, icc: bytes | None) -> bytes:
    out = img.copy()
    if max(out.size) > max_px:
        out.thumbnail((max_px, max_px), Image.Resampling.LANCZOS)
    out.info = {}  # never carry EXIF / XMP / comments into the stored file
    buf = io.BytesIO()
    params: dict[str, Any] = {"format": "WEBP", "quality": quality, "method": 4}
    if icc:
        params["icc_profile"] = icc
    out.save(buf, **params)
    return buf.getvalue()


def process_photo(data: bytes) -> dict[str, Any]:
    """Validate + normalise one upload → {full, thumb, width, height, taken_at}. Raises PlacesError."""
    if Image is None:
        raise PlacesError(503, "photo uploads need Pillow on the server")
    if not data:
        raise PlacesError(400, "photo is empty")
    if len(data) > MAX_PHOTO_BYTES:
        raise PlacesError(413, f"each photo must be at most {MAX_PHOTO_BYTES // (1024 * 1024)} MB")
    kind = sniff_image(data)
    if kind is None:
        raise PlacesError(415, "photos must be JPEG, PNG, WebP or HEIC")
    if kind == "heic" and not _heif_ready():
        raise PlacesError(415, "HEIC photos aren't supported on this server yet; share it as JPEG")
    allowed = {"jpeg": {"JPEG", "MPO"}, "png": {"PNG"}, "webp": {"WEBP"}, "heic": {"HEIF", "HEIC"}}[kind]
    try:
        img = Image.open(io.BytesIO(data))
        if img.format not in allowed:
            raise PlacesError(415, "photo contents don't match its type")
        w0, h0 = img.size
        if w0 <= 0 or h0 <= 0 or w0 * h0 > MAX_PHOTO_PIXELS:
            raise PlacesError(400, "photo dimensions are too large")
        exif = img.getexif()
        taken_at = _exif_taken_at(exif)
        icc = img.info.get("icc_profile")
        if img.format == "JPEG":
            img.draft("RGB", (PHOTO_FULL_PX, PHOTO_FULL_PX))  # DCT-scaled decode: far less work for big phone shots
        img.seek(0)
        img.load()
        img = ImageOps.exif_transpose(img)
        has_alpha = img.mode in ("RGBA", "LA", "PA") or (img.mode == "P" and "transparency" in img.info)
        img = img.convert("RGBA" if has_alpha else "RGB")
        full = _encode_webp(img, PHOTO_FULL_PX, 82, icc)
        thumb = _encode_webp(img, PHOTO_THUMB_PX, 76, icc)
        with Image.open(io.BytesIO(full)) as check:
            width, height = check.size
    except PlacesError:
        raise
    except Exception as e:  # truncated / corrupt / decompression bomb
        raise PlacesError(400, f"couldn't read that photo ({type(e).__name__})") from None
    return {"full": full, "thumb": thumb, "width": width, "height": height, "taken_at": taken_at}


class UploadPart:
    __slots__ = ("name", "filename", "content_type", "data")

    def __init__(self, name: str, filename: str | None, content_type: str, data: bytes) -> None:
        self.name = name
        self.filename = filename
        self.content_type = content_type
        self.data = data

    def text(self) -> str:
        return self.data.decode("utf-8", "replace")


_BOUNDARY_RE = re.compile(r'boundary=(?:"([^"]{1,200})"|([^\s;,]{1,200}))', re.IGNORECASE)
_DISP_PARAM_RE = re.compile(r';\s*([a-zA-Z*]+)\s*=\s*(?:"((?:[^"\\]|\\.)*)"|([^;\s]*))')
MAX_MULTIPART_PARTS = 40


def parse_multipart(content_type: str, body: bytes) -> list[UploadPart]:
    """Minimal RFC 7578 `multipart/form-data` parser (the stdlib `cgi` module is gone in 3.13+)."""
    ctype = (content_type or "").split(";", 1)[0].strip().lower()
    if ctype != "multipart/form-data":
        raise PlacesError(415, "send photos as multipart/form-data")
    m = _BOUNDARY_RE.search(content_type or "")
    if not m:
        raise PlacesError(400, "multipart boundary is missing")
    # A delimiter is CRLF + "--" + boundary; prefixing CRLF lets the very first one match too.
    delim = b"\r\n--" + (m.group(1) or m.group(2)).encode("latin-1")
    chunks = (b"\r\n" + body).split(delim)
    if len(chunks) < 3 or not chunks[-1].startswith(b"--"):
        raise PlacesError(400, "malformed multipart body")
    if len(chunks) - 2 > MAX_MULTIPART_PARTS:
        raise PlacesError(400, "too many form fields")
    parts: list[UploadPart] = []
    for chunk in chunks[1:-1]:
        line_end = chunk.find(b"\r\n")  # rest of the delimiter line (optional transport padding)
        if line_end < 0 or chunk[:line_end].strip(b" \t"):
            raise PlacesError(400, "malformed multipart body")
        head, sep, data = chunk[line_end + 2:].partition(b"\r\n\r\n")
        if not sep:
            raise PlacesError(400, "malformed multipart part")
        headers: dict[str, str] = {}
        for line in head.decode("utf-8", "replace").split("\r\n"):
            k, _, v = line.partition(":")
            headers[k.strip().lower()] = v.strip()
        disp = headers.get("content-disposition", "")
        if not disp.lower().startswith("form-data"):
            continue
        params = {}
        for pm in _DISP_PARAM_RE.finditer(disp):
            params[pm.group(1).lower()] = pm.group(2) if pm.group(2) is not None else pm.group(3)
        name = params.get("name") or ""
        filename = params.get("filename")
        if params.get("filename*"):
            raw = params["filename*"]
            filename = urllib.parse.unquote(raw.split("''", 1)[-1])
        parts.append(UploadPart(name, filename, headers.get("content-type", ""), data))
    return parts


def _safe_photo_name(name: str) -> bool:
    return bool(re.fullmatch(r"\d{1,19}-[0-9a-f]{16}(?:-t)?\.webp", name or ""))


# ---------------------------------------------------------------- SSRF-safe fetching

FETCH_TIMEOUT_SEC = 4.0
RESOLVE_DEADLINE_SEC = 9.0
MAX_REDIRECTS = 5
MAX_HTML_BYTES = 512 * 1024
MAX_THUMB_BYTES = 3 * 1024 * 1024
BROWSER_UA = _lp.USER_AGENT
# Instagram only serves Open Graph tags to link-preview crawlers; a browser UA gets an empty shell.
PREVIEW_BOT_UA = "facebookexternalhit/1.1 (+http://www.facebook.com/externalhit_uatext.php)"
HTML_TYPES = frozenset({"text/html", "application/xhtml+xml"})
IMAGE_TYPES = {"image/jpeg": ".jpg", "image/png": ".png", "image/webp": ".webp", "image/gif": ".gif"}


class FetchResult:
    __slots__ = ("status", "location", "content_type", "body")

    def __init__(self, status: int, location: str | None, content_type: str, body: bytes) -> None:
        self.status = status
        self.location = location
        self.content_type = content_type
        self.body = body

    @property
    def mime(self) -> str:
        return (self.content_type or "").split(";", 1)[0].strip().lower()


def http_request_once(
    parsed: urllib.parse.SplitResult,
    connect_ip: str,
    port: int,
    *,
    user_agent: str,
    accept: str,
    allowed_types: frozenset[str] | set[str],
    max_bytes: int,
    timeout: float = FETCH_TIMEOUT_SEC,
) -> FetchResult:
    """One GET to an already-vetted IP (TLS SNI + cert check against the real hostname)."""
    scheme = parsed.scheme.lower()
    hostname = parsed.hostname or ""
    target = (parsed.path or "/") + (f"?{parsed.query}" if parsed.query else "")
    if scheme == "https":
        conn = _lp._PinnedHTTPSConnection(connect_ip, port, hostname, timeout=timeout,
                                          context=ssl.create_default_context())
    else:
        conn = _lp._PinnedHTTPConnection(connect_ip, port, timeout=timeout)
    headers = {
        "Host": _lp._format_host_header(hostname, scheme, port),
        "User-Agent": user_agent,
        "Accept": accept,
        "Accept-Language": "en-IN,en;q=0.9",
        "Accept-Encoding": "identity",
        "Connection": "close",
    }
    try:
        conn.request("GET", target, headers=headers)
        resp = conn.getresponse()
        ctype = resp.getheader("Content-Type") or ""
        location = resp.getheader("Location")
        if resp.status in (301, 302, 303, 307, 308) and location:
            return FetchResult(resp.status, location, ctype, b"")
        if not 200 <= resp.status < 300:
            return FetchResult(resp.status, None, ctype, b"")
        if ctype.split(";", 1)[0].strip().lower() not in allowed_types:
            return FetchResult(resp.status, None, ctype, b"")
        data = resp.read(max_bytes + 1)
        # HTML heads are enough for meta tags, so a long page is truncated; an oversized image is refused.
        if len(data) > max_bytes and any(t.startswith("image/") for t in allowed_types):
            return FetchResult(413, None, ctype, b"")
        return FetchResult(resp.status, None, ctype, data[:max_bytes])
    finally:
        try:
            conn.close()
        except Exception:
            pass


class SafeFetcher:
    """Follows redirects manually, re-validating every hop against the SSRF rules."""

    def __init__(
        self,
        resolver: Callable[..., Any] = socket.getaddrinfo,
        requester: Callable[..., FetchResult] = http_request_once,
        clock: Callable[[], float] = time.monotonic,
    ) -> None:
        self.resolver = resolver
        self.requester = requester
        self.clock = clock

    def validate(self, url: str) -> tuple[urllib.parse.SplitResult, str, int]:
        """Raise ValueError unless `url` is http(s) and every resolved address is public."""
        host = (urllib.parse.urlsplit(url.strip()).hostname or "") if isinstance(url, str) else ""
        try:
            ipaddress.ip_address(host)
            literal = True
        except ValueError:
            literal = False
        if literal and _lp._is_disallowed_ip(host):
            raise ValueError(f"blocked destination ip: {host}")
        if host.lower() in ("localhost", "localhost.localdomain") or host.lower().endswith((".local", ".internal", ".lan", ".ts.net")):
            raise ValueError(f"blocked destination host: {host}")
        return _lp.validate_and_resolve_url(url, resolver=self.resolver)

    def fetch(
        self,
        url: str,
        *,
        user_agent: str = BROWSER_UA,
        accept: str = "text/html,application/xhtml+xml;q=0.9,*/*;q=0.8",
        allowed_types: frozenset[str] | set[str] = HTML_TYPES,
        max_bytes: int = MAX_HTML_BYTES,
        deadline: float | None = None,
        stop_redirect: Callable[[str], bool] | None = None,
    ) -> tuple[str, FetchResult | None, list[str], str | None]:
        """Return (final_url, result_or_None, chain_of_urls, error_or_None)."""
        chain = [url]
        current = url
        for _hop in range(MAX_REDIRECTS + 1):
            if deadline is not None and self.clock() >= deadline:
                return current, None, chain, "timed out"
            try:
                parsed, ip, port = self.validate(current)
            except ValueError as e:
                return current, None, chain, f"blocked: {e}"
            timeout = FETCH_TIMEOUT_SEC
            if deadline is not None:
                timeout = max(0.5, min(timeout, deadline - self.clock()))
            try:
                res = self.requester(parsed, ip, port, user_agent=user_agent, accept=accept,
                                     allowed_types=allowed_types, max_bytes=max_bytes, timeout=timeout)
            except Exception as e:  # network errors, TLS failures, timeouts
                return current, None, chain, f"fetch failed: {type(e).__name__}"
            if res.status in (301, 302, 303, 307, 308) and res.location:
                nxt = urllib.parse.urljoin(current, res.location.strip())
                chain.append(nxt)
                if stop_redirect is not None and stop_redirect(nxt):
                    return nxt, None, chain, None
                current = nxt
                continue
            if not 200 <= res.status < 300:
                return current, None, chain, f"http {res.status}"
            if not res.body:
                return current, None, chain, "empty or unsupported response"
            return current, res, chain, None
        return current, None, chain, "too many redirects"


# ---------------------------------------------------------------- URL parsing helpers

_URL_IN_TEXT_RE = re.compile(r"https?://[^\s<>\"'`]+", re.IGNORECASE)
_BARE_URL_RE = re.compile(
    r"(?<![\w/.@])((?:www\.)?(?:maps\.app\.goo\.gl|goo\.gl/maps|maps\.google\.[a-z.]+|google\.[a-z.]+/maps|"
    r"instagram\.com|instagr\.am)/[^\s<>\"'`]*)",
    re.IGNORECASE,
)
_TRAILING_PUNCT = ".,;:!?)]}'\"”’»"
_COORD_RE = re.compile(r"^\s*(-?\d{1,2}(?:\.\d+)?)\s*,\s*(-?\d{1,3}(?:\.\d+)?)\s*$")
_AT_COORD_RE = re.compile(r"@(-?\d{1,2}\.\d+),(-?\d{1,3}\.\d+)")
_PIN_COORD_RE = re.compile(r"!3d(-?\d{1,2}\.\d+)!4d(-?\d{1,3}\.\d+)")
_CENTER_RE = re.compile(r"center=(-?\d{1,2}\.\d+)(?:%2C|,)(-?\d{1,3}\.\d+)", re.IGNORECASE)
_PIN_EMOJI_RE = re.compile(r"📍\s*([^\n#|•]+)")
_HANDLE_FROM_DESC_RE = re.compile(r"-\s*@?([A-Za-z0-9._]{1,30})\s+on\s+[^:]{3,40}:\s*", re.IGNORECASE)
_TITLE_ON_IG_RE = re.compile(r"^(.*?)\s+on\s+Instagram\s*:?\s*(.*)$", re.IGNORECASE | re.DOTALL)
_GENERIC_TITLES = {"google maps", "instagram", "login • instagram", "instagram photos and videos", "google"}


def _strip_trailing(url: str) -> str:
    while url and url[-1] in _TRAILING_PUNCT:
        if url[-1] == ")" and url.count("(") >= url.count(")"):
            break
        url = url[:-1]
    return url


def extract_url(text: str) -> tuple[str | None, list[str]]:
    """Pick the best URL out of pasted share text; return (url, remaining non-URL lines)."""
    if not isinstance(text, str):
        return None, []
    raw = text.strip()[:8000]
    found = [_strip_trailing(m.group(0)) for m in _URL_IN_TEXT_RE.finditer(raw)]
    if not found:
        found = ["https://" + _strip_trailing(m.group(1)) for m in _BARE_URL_RE.finditer(raw)]
    found = [u for u in found if len(u) > len("https://x.y")]
    url = None
    for u in found:
        k = classify_url(u)
        if k in ("google_maps", "instagram"):
            url = u
            break
    if url is None and found:
        url = found[0]
    rest = raw
    for u in found:
        rest = rest.replace(u, " ")
    rest = _BARE_URL_RE.sub(" ", rest)
    lines = [re.sub(r"\s+", " ", ln).strip(" -–—|•·:") for ln in rest.splitlines()]
    return url, [ln for ln in lines if ln]


def _is_instagram_host(host: str) -> bool:
    h = host.lower()
    return h in ("instagram.com", "www.instagram.com", "m.instagram.com", "instagr.am", "www.instagr.am")


def _is_google_host(host: str) -> bool:
    h = host.lower()
    return bool(re.fullmatch(r"(?:www\.|maps\.)?google\.(?:com|co\.[a-z]{2}|com\.[a-z]{2}|[a-z]{2})", h))


def classify_url(url: str) -> str:
    try:
        parts = urllib.parse.urlsplit(url)
    except ValueError:
        return "web"
    host = (parts.hostname or "").lower()
    path = parts.path or ""
    if host in ("maps.app.goo.gl",) or (host == "goo.gl" and path.startswith("/maps")):
        return "google_maps"
    if _is_google_host(host) and (host.startswith("maps.") or path.startswith("/maps")):
        return "google_maps"
    if _is_instagram_host(host):
        return "instagram"
    return "web"


# Known neighbourhoods, longest-first match; values are the canonical display names.
_AREA_ALIASES: tuple[tuple[str, str], ...] = (
    ("hsr layout", "HSR"), ("hsr", "HSR"), ("koramangala", "Koramangala"), ("indiranagar", "Indiranagar"),
    ("indira nagar", "Indiranagar"), ("jp nagar", "JP Nagar"), ("j.p. nagar", "JP Nagar"), ("jayanagar", "Jayanagar"),
    ("whitefield", "Whitefield"), ("mg road", "MG Road"), ("m.g. road", "MG Road"), ("church street", "Church Street"),
    ("brigade road", "Brigade Road"), ("lavelle road", "Lavelle Road"), ("ub city", "UB City"),
    ("malleshwaram", "Malleshwaram"), ("malleswaram", "Malleshwaram"), ("basavanagudi", "Basavanagudi"),
    ("btm layout", "BTM"), ("btm", "BTM"), ("bellandur", "Bellandur"), ("sarjapur", "Sarjapur"),
    ("marathahalli", "Marathahalli"), ("hebbal", "Hebbal"), ("yelahanka", "Yelahanka"), ("frazer town", "Frazer Town"),
    ("cunningham road", "Cunningham Road"), ("residency road", "Residency Road"), ("richmond town", "Richmond Town"),
    ("sadashivanagar", "Sadashivanagar"), ("rajajinagar", "Rajajinagar"), ("banashankari", "Banashankari"),
    ("electronic city", "Electronic City"), ("domlur", "Domlur"), ("ulsoor", "Ulsoor"), ("halasuru", "Ulsoor"),
    ("cooke town", "Cooke Town"), ("kalyan nagar", "Kalyan Nagar"), ("hbr layout", "HBR Layout"),
    ("bannerghatta", "Bannerghatta Road"), ("old airport road", "Old Airport Road"), ("kammanahalli", "Kammanahalli"),
    ("rt nagar", "RT Nagar"), ("vasanth nagar", "Vasanth Nagar"), ("shivajinagar", "Shivajinagar"),
    ("seshadripuram", "Seshadripuram"), ("wilson garden", "Wilson Garden"), ("shanthinagar", "Shanthinagar"),
    ("hennur", "Hennur"), ("thanisandra", "Thanisandra"), ("sahakar nagar", "Sahakar Nagar"), ("jakkur", "Jakkur"),
    ("devanahalli", "Devanahalli"), ("nandi hills", "Nandi Hills"), ("kanakapura", "Kanakapura Road"),
    ("sanjay nagar", "Sanjay Nagar"), ("rr nagar", "RR Nagar"), ("vijayanagar", "Vijayanagar"),
    ("anjuna", "Anjuna"), ("vagator", "Vagator"), ("assagao", "Assagao"), ("candolim", "Candolim"),
    ("calangute", "Calangute"), ("baga", "Baga"), ("panjim", "Panjim"), ("panaji", "Panjim"), ("morjim", "Morjim"),
    ("palolem", "Palolem"), ("siolim", "Siolim"), ("arpora", "Arpora"), ("bandra", "Bandra"),
    ("lower parel", "Lower Parel"), ("colaba", "Colaba"), ("juhu", "Juhu"), ("andheri", "Andheri"),
    ("hauz khas", "Hauz Khas"), ("connaught place", "Connaught Place"), ("jubilee hills", "Jubilee Hills"),
    ("banjara hills", "Banjara Hills"), ("koregaon park", "Koregaon Park"),
)
_GOA_AREAS = {"Anjuna", "Vagator", "Assagao", "Candolim", "Calangute", "Baga", "Panjim", "Morjim", "Palolem",
              "Siolim", "Arpora"}
_CITY_ALIASES: tuple[tuple[str, str], ...] = (
    ("bengaluru", "Bengaluru"), ("bangalore", "Bengaluru"), ("mumbai", "Mumbai"), ("bombay", "Mumbai"),
    ("new delhi", "Delhi"), ("delhi", "Delhi"), ("gurugram", "Gurugram"), ("gurgaon", "Gurugram"),
    ("noida", "Noida"), ("goa", "Goa"), ("pune", "Pune"), ("hyderabad", "Hyderabad"), ("chennai", "Chennai"),
    ("kolkata", "Kolkata"), ("jaipur", "Jaipur"), ("udaipur", "Udaipur"), ("mysuru", "Mysuru"),
    ("mysore", "Mysuru"), ("coorg", "Coorg"), ("madikeri", "Coorg"), ("chikmagalur", "Chikmagalur"),
    ("chikkamagaluru", "Chikmagalur"), ("pondicherry", "Pondicherry"), ("puducherry", "Pondicherry"),
    ("kochi", "Kochi"), ("ooty", "Ooty"), ("hampi", "Hampi"), ("gokarna", "Gokarna"), ("manali", "Manali"),
    ("rishikesh", "Rishikesh"),
)
_STATES = {"karnataka", "maharashtra", "goa", "kerala", "tamil nadu", "telangana", "delhi", "india",
           "west bengal", "rajasthan", "haryana", "uttar pradesh", "himachal pradesh", "uttarakhand"}


def _word_find(hay: str, needle: str) -> bool:
    return re.search(r"(?<![a-z])" + re.escape(needle) + r"(?![a-z])", hay) is not None


def guess_area_city(text: str | None) -> tuple[str | None, str | None]:
    if not text:
        return None, None
    hay = text.lower()
    area = next((canon for alias, canon in _AREA_ALIASES if _word_find(hay, alias)), None)
    city = next((canon for alias, canon in _CITY_ALIASES if _word_find(hay, alias)), None)
    if area in _GOA_AREAS:
        city = "Goa"
    if area is None and city and "," in text:
        # "12, Some Rd, Sanjaynagar Main, Bengaluru, Karnataka 560094": the segment before the city.
        segs = [s.strip() for s in text.split(",") if s.strip()]
        city_aliases = {a for a, c in _CITY_ALIASES if c == city}
        idx = next((i for i, s in enumerate(segs) if s.lower() in city_aliases), -1)
        if idx >= 2:
            cand = segs[idx - 1]
            if not re.search(r"\d", cand) and len(cand) <= 40:
                area = cand
    return area, city


_CATEGORY_KEYWORDS: tuple[tuple[str, tuple[str, ...]], ...] = (
    ("dessert", ("dessert", "bakery", "bakehouse", "ice cream", "gelato", "patisserie", "cake", "waffle",
                 "donut", "doughnut", "creamery", "chocolatier", "boulangerie")),
    ("cafe", ("cafe", "café", "coffee", "roastery", "roasters", "tea room", "teahouse")),
    ("bar", ("brewpub", "brewery", "microbrewery", "taproom", "pub", "cocktail", "speakeasy", "lounge",
             "wine bar", "bar")),
    ("street_food", ("street food", "chaat", "food truck", "darshini", "stall", "thattu", "pani puri")),
    ("restaurant", ("restaurant", "dining", "bistro", "kitchen", "eatery", "biryani", "diner", "brasserie",
                    "dhaba", "thali", "trattoria", "pizzeria", "steakhouse", "sushi", "ramen")),
)


def guess_keyword(table: tuple[tuple[str, tuple[str, ...]], ...], *texts: str | None) -> str | None:
    """First key of `table` with one of its words in the texts."""
    hay = " ".join(t for t in texts if t).lower()
    for cat, words in table:
        if any(re.search(r"(?<![a-z])" + re.escape(w) + r"(?:s|es)?(?![a-z])", hay) for w in words):
            return cat
    return None


def guess_category(*texts: str | None) -> str | None:
    return guess_keyword(_CATEGORY_KEYWORDS, *texts)


def _num_pair(a: str, b: str) -> tuple[float, float] | None:
    try:
        lat, lng = float(a), float(b)
    except ValueError:
        return None
    if abs(lat) > 90 or abs(lng) > 180 or (lat == 0 and lng == 0):
        return None
    return round(lat, 7), round(lng, 7)


def parse_maps_url(url: str) -> dict[str, Any]:
    """Name / address / coordinates encoded in a Google Maps URL (no network)."""
    out: dict[str, Any] = {}
    try:
        parts = urllib.parse.urlsplit(url)
    except ValueError:
        return out
    path = parts.path or ""
    qs = urllib.parse.parse_qs(parts.query)
    m = re.search(r"/maps/place/([^/@]+)", path)
    if m:
        raw = urllib.parse.unquote_plus(m.group(1)).strip()
        if raw and not _COORD_RE.match(raw):
            name, _, addr = raw.partition(",")
            out["name"] = name.strip()
            if addr.strip():
                out["address"] = addr.strip()
    m = re.search(r"/maps/search/([^/@]+)", path)
    if m and "name" not in out:
        raw = urllib.parse.unquote_plus(m.group(1)).strip()
        if raw and not _COORD_RE.match(raw):
            name, _, addr = raw.partition(",")
            out["name"] = name.strip()
            if addr.strip():
                out["address"] = addr.strip()
    full = urllib.parse.unquote(url)
    pin = _PIN_COORD_RE.search(full)
    at = _AT_COORD_RE.search(full)
    coords = None
    if pin:
        coords = _num_pair(pin.group(1), pin.group(2))
    if coords is None and at:
        coords = _num_pair(at.group(1), at.group(2))
    for key in ("q", "query", "daddr", "destination"):
        val = (qs.get(key) or [""])[0].strip()
        if not val:
            continue
        cm = _COORD_RE.match(val)
        if cm:
            coords = coords or _num_pair(cm.group(1), cm.group(2))
        elif "name" not in out:
            name, _, addr = val.partition(",")
            if name.strip():
                out["name"] = name.strip()
            if addr.strip():
                out["address"] = addr.strip()
        break
    for key in ("ll", "sll", "center"):
        val = (qs.get(key) or [""])[0]
        cm = _COORD_RE.match(val) if val else None
        if cm and coords is None:
            coords = _num_pair(cm.group(1), cm.group(2))
    if coords:
        out["lat"], out["lng"] = coords
    return out


def _parse_meta(body: bytes, content_type: str) -> tuple[dict[str, str], str]:
    parser = _lp._MetadataParser()
    try:
        parser.feed(_lp._decode_html(body, content_type))
        parser.close()
    except Exception:
        pass
    return parser.meta, parser.title_tag


def _txt(val: Any, limit: int) -> str | None:
    if not val:
        return None
    s = re.sub(r"\s+", " ", str(val)).strip()
    if not s or s.lower() in _GENERIC_TITLES:
        return None
    return s if len(s) <= limit else s[: limit - 1].rstrip() + "…"


def _public_image(raw: str | None, base: str) -> str | None:
    if not raw or not raw.strip():
        return None
    u = urllib.parse.urljoin(base, raw.strip())
    p = urllib.parse.urlsplit(u)
    if p.scheme.lower() not in ("http", "https") or not p.hostname:
        return None
    return u


def _ig_place_guess(caption: str | None) -> tuple[str | None, str | None]:
    """'📍 Toit, Indiranagar' → ('Toit', 'Indiranagar location text')."""
    if not caption:
        return None, None
    m = _PIN_EMOJI_RE.search(caption)
    if not m:
        return None, None
    line = re.split(r"[\n\"“”]", m.group(1))[0].strip(" .-–—")
    line = re.sub(r"\s+", " ", line)
    if not line:
        return None, None
    name, _, rest = line.partition(",")
    name = re.sub(r"^@", "", name.strip())
    if len(name) > MAX_NAME or len(name) < 2:
        return None, line
    return name, line


# ---------------------------------------------------------------- thumbnails


def _safe_thumb_name(name: str) -> bool:
    return bool(re.fullmatch(r"\d{1,19}-[0-9a-f]{8,40}\.(?:jpg|png|webp|gif)", name or ""))


# ---------------------------------------------------------------- service


_PLACE_RE = re.compile(r"/api/places/(\d{1,19})")
_COMMENTS_RE = re.compile(r"/api/places/(\d{1,19})/comments")
_COMMENT_RE = re.compile(r"/api/places/(\d{1,19})/comments/(\d{1,19})")
_RATE_RE = re.compile(r"/api/places/(\d{1,19})/rate")
_ITEMS_RE = re.compile(r"/api/places/(\d{1,19})/items")
_ITEM_RE = re.compile(r"/api/places/(\d{1,19})/items/(\d{1,19})")
_THUMB_RE = re.compile(r"/api/places/(\d{1,19})/thumbnail")
_PHOTOS_RE = re.compile(r"/api/places/(\d{1,19})/photos")
_PHOTO_RE = re.compile(r"/api/places/(\d{1,19})/photos/(\d{1,19})")
_SPA_RE = re.compile(r"/(?:pc/)?places(?:/\d{1,19})?/?")


def is_spa_path(raw_path: str) -> bool:
    """`/places`, `/pc/places` and per-place deep links (`/places/12`), with or without a trailing slash."""
    return bool(raw_path) and _SPA_RE.fullmatch(raw_path) is not None


def match_thumbnail_path(path: str) -> int | None:
    m = _THUMB_RE.fullmatch(path or "")
    return int(m.group(1)) if m else None


def match_photo_path(path: str) -> tuple[int, int] | None:
    """`/api/places/<id>/photos/<photo_id>` → (place_id, photo_id)."""
    m = _PHOTO_RE.fullmatch(path or "")
    return (int(m.group(1)), int(m.group(2))) if m else None


def match_photos_upload_path(path: str) -> int | None:
    m = _PHOTOS_RE.fullmatch(path or "")
    return int(m.group(1)) if m else None


def is_places_path(path: str) -> bool:
    return path == "/api/places" or path.startswith("/api/places/")


class SharedLogbook:
    """Who is asking, and the rules both logbooks apply to ratings, board positions and comments."""

    NOUN = ""             # key of one entry in responses, also used in messages
    store: LogbookStore
    _principal_fn: Callable[[], Any]

    # ------------------------------------------------------------ identity

    def _principal(self) -> Any:
        try:
            return self._principal_fn()
        except Exception:
            return None

    def _actor(self) -> tuple[str, bool]:
        """(person_id, is_admin) for the current request."""
        p = self._principal()
        if p is None:
            return "ayush", True  # in-process / system callers
        uid = str(getattr(p, "user_id", "") or "").strip().lower()
        is_admin = bool(getattr(p, "is_admin", False))
        if uid in PEOPLE:
            return uid, is_admin
        if is_admin:
            return "ayush", True
        raise PlacesError(403, "Forbidden: not part of the shared logbook")

    def _person(self, raw: Any, actor: str, is_admin: bool, field: str) -> str:
        if raw is None or raw == "":
            return actor
        who = str(raw).strip().lower()
        if who not in PEOPLE:
            raise PlacesError(400, f"{field} must be one of: {', '.join(PEOPLE)}")
        if who != actor and not is_admin:
            raise PlacesError(403, f"Forbidden: only an admin can set {field} for someone else")
        return who

    # ------------------------------------------------------------ shared fields

    @staticmethod
    def _board_fields(b: dict[str, Any]) -> dict[str, Any]:
        """Canvas position: shared by both people, always sent as a pair (both numbers, or both null)."""
        if "board_x" not in b and "board_y" not in b:
            return {}
        if "board_x" not in b or "board_y" not in b:
            raise PlacesError(400, "board_x and board_y must be sent together")
        bx, by = _clean_board(b.get("board_x"), "board_x"), _clean_board(b.get("board_y"), "board_y")
        if (bx is None) != (by is None):
            raise PlacesError(400, "board_x and board_y must both be numbers or both be null")
        return {"board_x": bx, "board_y": by}

    def _added_by_field(self, b: dict[str, Any], current: dict[str, Any] | None, actor: str, is_admin: bool) -> dict[str, Any]:
        if "added_by" not in b and current is not None:
            return {}
        who = self._person(b.get("added_by"), actor, is_admin, "added_by")
        if current is not None and who != current.get("added_by") and not is_admin:
            raise PlacesError(403, f"Forbidden: only an admin can change who added a {self.NOUN}")
        return {"added_by": who}

    @staticmethod
    def _rating_fields(b: dict[str, Any], current: dict[str, Any] | None, actor: str, is_admin: bool) -> dict[str, Any]:
        """Own column freely, partner's column only for admins (unchanged values are ignored so a client
        can PATCH back a whole object)."""
        f: dict[str, Any] = {}
        if "rating" in b:
            f[f"rating_{actor}"] = _clean_rating(b.get("rating"), "rating")
        for person in PEOPLE:
            key = f"rating_{person}"
            if key not in b:
                continue
            val = _clean_rating(b.get(key), key)
            existing = None if current is None else current.get(key)
            if person != actor and not is_admin:
                if val == existing:
                    continue
                raise PlacesError(403, "Forbidden: you can only change your own rating")
            f[key] = val
        return f

    # ------------------------------------------------------------ comments

    def _present(self, row: dict[str, Any]) -> dict[str, Any]:
        raise NotImplementedError

    def _entry(self, entry_id: int) -> dict[str, Any] | None:
        row = self.store.get(entry_id)  # type: ignore[attr-defined]
        return self._present(row) if row else None

    def add_comment(self, entry_id: int, b: dict[str, Any]):
        actor, _ = self._actor()
        body = _clean_str(b.get("body"), "body", MAX_COMMENT, required=True, multiline=True)
        row = self.store.add_comment(entry_id, str(body), actor)
        if row is None:
            raise PlacesError(404, f"{self.NOUN} not found")
        return 201, {"ok": True, "comment": present_comment(row), self.NOUN: self._entry(entry_id)}

    def delete_comment(self, entry_id: int, comment_id: int):
        actor, is_admin = self._actor()
        row = self.store.get_comment(entry_id, comment_id)
        if row is None:
            raise PlacesError(404, "comment not found")
        if row["added_by"] != actor and not is_admin:
            raise PlacesError(403, "Forbidden: you can only delete your own comments")
        self.store.delete_comment(entry_id, comment_id)
        return 200, {"ok": True, "deleted": comment_id, self.NOUN: self._entry(entry_id)}


class PhotoLogbook(SharedLogbook):
    """A shared logbook with photo uploads: every file is re-encoded, private, and named by us."""

    store: PhotoStore

    def _photo_extra(self, entry_id: int, b: dict[str, Any]) -> dict[str, Any]:
        """Validated values for the store's `PHOTO_EXTRA` columns present in a request."""
        return {}

    def _photo_path(self, name: str | None) -> str | None:
        if not name or not _safe_photo_name(str(name)):
            return None
        root = os.path.realpath(self.store.photos_dir)
        path = os.path.realpath(os.path.join(root, str(name)))
        if os.path.dirname(path) != root:
            return None
        return path

    def _remove_photo_files(self, row: dict[str, Any]) -> None:
        for key in ("filename", "thumb_filename"):
            path = self._photo_path(row.get(key))
            if path:
                try:
                    os.unlink(path)
                except OSError:
                    pass

    def _write_private(self, name: str, data: bytes) -> None:
        root = self.store.photos_dir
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

    def list_photos(self, entry_id: int):
        rows = self.store.photo_rows(entry_id)
        if rows is None:
            raise PlacesError(404, f"{self.NOUN} not found")
        photos = [present_photo(row, self.store.TABLE, self.store._key) for row in rows]
        if "item_id" in self.store.PHOTO_EXTRA:
            for photo, row in zip(photos, rows):
                photo.update(item_id=row["item_id"], item_name=row["item_name"])
        return 200, {"photos": photos}

    def upload_photos(self, entry_id: int, parts: list[UploadPart]):
        """POST /api/<board>/<id>/photos (multipart): 1..10 `file` parts plus an optional `caption`."""
        actor, _ = self._actor()
        if self.store.parent(entry_id) is None:
            raise PlacesError(404, f"{self.NOUN} not found")
        files = [pt for pt in parts if pt.filename is not None or pt.name in ("file", "files", "file[]", "photo", "photos")]
        files = [pt for pt in files if pt.data or pt.filename]
        fields = {pt.name: pt.text() for pt in parts if pt not in files}
        if not files:
            raise PlacesError(400, "attach at least one photo as a `file` part")
        if len(files) > MAX_PHOTOS_PER_UPLOAD:
            raise PlacesError(400, f"at most {MAX_PHOTOS_PER_UPLOAD} photos per upload")
        caption = _clean_str(fields.get("caption"), "caption", MAX_CAPTION, multiline=True)
        extra = self._photo_extra(entry_id, fields)
        processed = []
        for i, pt in enumerate(files):
            try:
                processed.append(process_photo(pt.data))
            except PlacesError as e:
                label = pt.filename or f"photo {i + 1}"
                raise PlacesError(e.status, f"{label}: {e.message}") from None
        written: list[dict[str, Any]] = []
        try:
            for ph in processed:
                stem = f"{entry_id}-{secrets.token_hex(8)}"
                full_name, thumb_name = f"{stem}.webp", f"{stem}-t.webp"
                self._write_private(full_name, ph["full"])
                written.append({"filename": full_name})
                self._write_private(thumb_name, ph["thumb"])
                written[-1]["thumb_filename"] = thumb_name
                written[-1].update({
                    "uploaded_by": actor, "caption": caption, **extra,
                    "width": ph["width"], "height": ph["height"], "taken_at": ph["taken_at"],
                })
            rows = self.store.add_photos(entry_id, written)
        except BaseException as e:
            for w in written:
                self._remove_photo_files(w)
            if isinstance(e, OSError):
                raise PlacesError(500, "couldn't store the photo") from None
            raise
        if rows is None:
            for w in written:
                self._remove_photo_files(w)
            raise PlacesError(404, f"{self.NOUN} not found")
        entry = self._entry(entry_id)
        ids = {int(r["id"]) for r in rows}
        photos = [ph for ph in (entry or {}).get("photos", []) if ph["id"] in ids]
        return 201, {"ok": True, "photos": photos, self.NOUN: entry}

    def update_photo(self, entry_id: int, photo_id: int, b: dict[str, Any]):
        self._actor()
        f: dict[str, Any] = {}
        if "caption" in b:
            f["caption"] = _clean_str(b.get("caption"), "caption", MAX_CAPTION, multiline=True)
        f.update(self._photo_extra(entry_id, b))
        if "is_cover" in b:
            f["is_cover"] = _clean_bool(b.get("is_cover"), "is_cover")
        if "position" in b:
            pos = b.get("position")
            if isinstance(pos, bool) or not isinstance(pos, (int, float)) or not float(pos).is_integer() or not 0 <= int(pos) <= 100_000:
                raise PlacesError(400, "position must be a whole number 0-100000")
            f["position"] = int(pos)
        row = self.store.update_photo(entry_id, photo_id, f)
        if row is None:
            raise PlacesError(404, "photo not found")
        entry = self._entry(entry_id)
        photo = next((ph for ph in (entry or {}).get("photos", []) if ph["id"] == photo_id), None)
        return 200, {"ok": True, "photo": photo, self.NOUN: entry}

    def delete_photo(self, entry_id: int, photo_id: int):
        self._actor()
        row = self.store.delete_photo(entry_id, photo_id)
        if row is None:
            raise PlacesError(404, "photo not found")
        self._remove_photo_files(row)
        return 200, {"ok": True, "deleted": photo_id, self.NOUN: self._entry(entry_id)}

    def photo_file(self, entry_id: int, photo_id: int, thumb: bool = False) -> tuple[int, Any]:
        """(200, (bytes, "image/webp", etag)) or (status, {error})."""
        try:
            self._actor()
        except PlacesError as e:
            return e.status, {"error": e.message}
        row = self.store.get_photo(entry_id, photo_id)
        if row is None:
            return 404, {"error": "photo not found"}
        name = row.get("thumb_filename" if thumb else "filename")
        path = self._photo_path(name)
        if not path or not os.path.isfile(path):
            return 404, {"error": "photo file is missing"}
        try:
            with open(path, "rb") as fh:
                data = fh.read(MAX_PHOTO_BYTES + 1)
        except OSError:
            return 404, {"error": "photo file is missing"}
        etag = '"' + os.path.splitext(str(name))[0].split("-", 1)[-1] + '"'  # files are immutable per name
        return 200, (data[:MAX_PHOTO_BYTES], "image/webp", etag)


class PlacesService(PhotoLogbook):
    NOUN = "place"

    def __init__(
        self,
        store: PlacesStore | None = None,
        fetcher: SafeFetcher | None = None,
        clock: Callable[[], float] = time.time,
        principal_fn: Callable[[], Any] | None = None,
    ) -> None:
        self._store = store
        self._store_lock = threading.Lock()
        self.fetcher = fetcher or SafeFetcher()
        self.clock = clock
        self._principal_fn = principal_fn or (
            _auth_users_mod.get_current_principal if _auth_users_mod is not None else (lambda: None)
        )

    @property
    def store(self) -> PlacesStore:
        if self._store is None:
            with self._store_lock:
                if self._store is None:
                    self._store = PlacesStore(clock=self.clock)
        return self._store

    def _present(self, row: dict[str, Any]) -> dict[str, Any]:
        return present_place(row)

    # ------------------------------------------------------------ routing

    def route(self, method: str, path: str, body: dict[str, Any] | None, qs: dict[str, list[str]] | None):
        """Return (status, payload) for `/api/places*` paths, else None."""
        if not is_places_path(path):
            return None
        m = method.upper()
        b = body if isinstance(body, dict) else {}
        q = qs or {}
        try:
            if path == "/api/places":
                if m in ("GET", "HEAD"):
                    return self.list_places(q)
                if m == "POST":
                    return self.create_place(b)
                return 405, {"error": "method not allowed"}
            if path == "/api/places/resolve-url":
                if m == "POST":
                    return self.resolve_url(b)
                return 405, {"error": "method not allowed"}
            if path == "/api/places/order-again":
                if m in ("GET", "HEAD"):
                    return self.order_again()
                return 405, {"error": "method not allowed"}
            mt = _PHOTO_RE.fullmatch(path)
            if mt:
                pid, phid = _int_id(mt.group(1)), _int_id(mt.group(2))
                if m == "PATCH":
                    return self.update_photo(pid, phid, b)
                if m == "DELETE":
                    return self.delete_photo(pid, phid)
                if m in ("GET", "HEAD"):
                    return 406, {"error": "photo bytes are served by the HTTP layer"}
                return 405, {"error": "method not allowed"}
            mt = _PHOTOS_RE.fullmatch(path)
            if mt:
                if m == "POST":
                    # JSON never carries photos; the HTTP layer hands multipart bodies to upload_photos().
                    return 415, {"error": "send photos as multipart/form-data"}
                if m in ("GET", "HEAD"):
                    return self.list_photos(_int_id(mt.group(1)))
                return 405, {"error": "method not allowed"}
            mt = _ITEM_RE.fullmatch(path)
            if mt:
                pid, iid = _int_id(mt.group(1)), _int_id(mt.group(2))
                if m == "PATCH":
                    return self.update_item(pid, iid, b)
                if m == "DELETE":
                    return self.delete_item(pid, iid)
                return 405, {"error": "method not allowed"}
            mt = _ITEMS_RE.fullmatch(path)
            if mt:
                if m == "POST":
                    return self.add_item(_int_id(mt.group(1)), b)
                return 405, {"error": "method not allowed"}
            mt = _COMMENTS_RE.fullmatch(path)
            if mt:
                if m == "POST":
                    return self.add_comment(_int_id(mt.group(1)), b)
                return 405, {"error": "method not allowed"}
            mt = _COMMENT_RE.fullmatch(path)
            if mt:
                if m == "DELETE":
                    return self.delete_comment(_int_id(mt.group(1)), _int_id(mt.group(2)))
                return 405, {"error": "method not allowed"}
            mt = _RATE_RE.fullmatch(path)
            if mt:
                if m == "POST":
                    return self.rate(_int_id(mt.group(1)), b)
                return 405, {"error": "method not allowed"}
            mt = _PLACE_RE.fullmatch(path)
            if mt:
                pid = _int_id(mt.group(1))
                if m in ("GET", "HEAD"):
                    return self.get_place(pid)
                if m == "PATCH":
                    return self.update_place(pid, b)
                if m == "DELETE":
                    return self.delete_place(pid)
                return 405, {"error": "method not allowed"}
            return 404, {"error": "not found"}
        except PlacesError as e:
            return e.status, {"error": e.message}
        except sqlite3.Error as e:
            return 500, {"error": f"places database error: {type(e).__name__}"}

    # ------------------------------------------------------------ list / read

    def list_places(self, qs: dict[str, list[str]]):
        def qv(key: str) -> str:
            return str((qs.get(key) or [""])[0] or "").strip()

        status = qv("status").lower()
        if status in ("", "all"):
            status = ""
        elif status not in STATUSES:
            raise PlacesError(400, f"status must be one of: all, {', '.join(STATUSES)}")
        added_by = qv("added_by").lower()
        if added_by in ("", "all"):
            added_by = ""
        elif added_by not in PEOPLE:
            raise PlacesError(400, f"added_by must be one of: all, {', '.join(PEOPLE)}")
        category = qv("category").lower()
        if category in ("", "all"):
            category = ""
        elif category not in CATEGORY_IDS:
            raise PlacesError(400, f"category must be one of: all, {', '.join(CATEGORY_IDS)}")
        area = qv("area").lower()
        query = qv("q").lower()[:120]
        sort = qv("sort").lower() or "recent"
        if sort not in SORTS:
            raise PlacesError(400, f"sort must be one of: {', '.join(SORTS)}")

        everything = [present_place(r) for r in self.store.list_all()]

        def matches_search(p: dict[str, Any]) -> bool:
            if area and (p.get("area") or "").lower() != area:
                return False
            if query:
                hay = " ".join(
                    [p["name"], p.get("area") or "", p.get("city") or "", p.get("notes") or "",
                     p["category_label"]] + [i["name"] for i in p["items"]]
                    + [ph["caption"] or "" for ph in p["photos"]]
                ).lower()
                if query not in hay:
                    return False
            return True

        candidates = [p for p in everything if matches_search(p)] if query or area else everything
        want = {"status": status, "added_by": added_by, "category": category}

        places = _matching(candidates, want)
        if sort == "name":
            places.sort(key=lambda p: (p["name"].lower(), -p["id"]))
        elif sort == "rating":
            places.sort(key=lambda p: (-_sort_score(p), -p["updated_at"], -p["id"]))
        elif sort == "visited":
            places.sort(key=lambda p: (p.get("visited_at") or "", p["updated_at"], p["id"]), reverse=True)
        else:
            places.sort(key=lambda p: (p["created_at"], p["id"]), reverse=True)
        places.sort(key=lambda p: not p["pinned"])  # stable: pinned places float to the top of any sort

        by_status = _matching(candidates, want, "status") if status else places
        by_person = _matching(candidates, want, "added_by") if added_by else places
        by_cat = _matching(candidates, want, "category") if category else places
        area_counts: dict[str, list[Any]] = {}
        for p in everything:
            a = (p.get("area") or "").strip()
            if a:
                ent = area_counts.setdefault(a.lower(), [a, 0])
                ent[1] += 1
        areas = [name for name, _ in sorted(area_counts.values(), key=lambda e: (-e[1], e[0].lower()))]
        cities = sorted({p["city"] for p in everything if p.get("city")})
        meta = {
            "areas": areas,
            "cities": cities,
            "categories": _facet(by_cat, "category", CATEGORIES),
            "people": [{"id": k, "name": v} for k, v in PEOPLE.items()],
            "counts": {
                "all": len(by_status),
                "want_to_go": sum(1 for p in by_status if p["status"] == "want_to_go"),
                "visited": sum(1 for p in by_status if p["status"] == "visited"),
                "ayush": sum(1 for p in by_person if p["added_by"] == "ayush"),
                "amrita": sum(1 for p in by_person if p["added_by"] == "amrita"),
                "total": len(everything),
                "pinned": sum(1 for p in everything if p["pinned"]),
                "photos": sum(p["photo_count"] for p in everything),
            },
        }
        return 200, {"places": places, "meta": meta}

    def get_place(self, place_id: int):
        row = self.store.get(place_id)
        if row is None:
            raise PlacesError(404, "place not found")
        return 200, {"place": present_place(row)}

    # ------------------------------------------------------------ writes

    def _place_fields(self, b: dict[str, Any], current: dict[str, Any] | None, actor: str, is_admin: bool) -> dict[str, Any]:
        f: dict[str, Any] = {}
        creating = current is None
        if creating or "name" in b:
            f["name"] = _clean_str(b.get("name"), "name", MAX_NAME, required=True)
        if "status" in b or creating:
            f["status"] = _clean_choice(b.get("status") or ("want_to_go" if creating else None), "status", STATUSES)
        if "category" in b or creating:
            f["category"] = _clean_category(b.get("category"))
        if "area" in b:
            f["area"] = _clean_str(b.get("area"), "area", MAX_AREA)
        if "city" in b or creating:
            f["city"] = _clean_str(b.get("city"), "city", MAX_AREA) or DEFAULT_CITY
        if "maps_url" in b:
            f["maps_url"] = _clean_url(b.get("maps_url"), "maps_url")
        if "instagram_url" in b:
            ig = _clean_url(b.get("instagram_url"), "instagram_url")
            f["instagram_url"] = clean_instagram_url(ig) if ig else None
        if "thumbnail_url" in b:
            f["thumbnail_url"] = _clean_url(b.get("thumbnail_url"), "thumbnail_url")
        if "notes" in b:
            f["notes"] = _clean_str(b.get("notes"), "notes", MAX_NOTES, multiline=True)
        if "lat" in b:
            f["lat"] = _clean_coord(b.get("lat"), "lat", 90)
        if "lng" in b:
            f["lng"] = _clean_coord(b.get("lng"), "lng", 180)
        if "pinned" in b:
            f["pinned"] = 1 if _clean_bool(b.get("pinned"), "pinned") else 0
        f.update(self._board_fields(b))
        f.update(self._added_by_field(b, current, actor, is_admin))
        f.update(self._rating_fields(b, current, actor, is_admin))
        # Status <-> visited_at: becoming visited stamps today unless a date was given; a
        # want-to-go place never carries a visit date.
        final_status = f.get("status") or (current or {}).get("status") or "want_to_go"
        if "visited_at" in b:
            f["visited_at"] = _clean_date(b.get("visited_at"))
        if final_status == "visited":
            became_visited = creating or (current or {}).get("status") != "visited"
            if became_visited and not f.get("visited_at"):
                f["visited_at"] = _today(self.clock)
        elif creating or "status" in b or "visited_at" in b:
            f["visited_at"] = None
        return f

    def _items_from_body(self, raw: Any, actor: str) -> list[dict[str, Any]]:
        if raw is None:
            return []
        if not isinstance(raw, list):
            raise PlacesError(400, "items must be a list")
        if len(raw) > 50:
            raise PlacesError(400, "at most 50 items can be added at once")
        out = []
        for it in raw:
            if isinstance(it, str):
                it = {"name": it}
            if not isinstance(it, dict):
                raise PlacesError(400, "each item must be an object or a name")
            out.append(self._item_fields(it, actor, creating=True))
        return out

    def _item_fields(self, b: dict[str, Any], actor: str, *, creating: bool) -> dict[str, Any]:
        f: dict[str, Any] = {}
        if creating or "name" in b:
            f["name"] = _clean_str(b.get("name"), "name", MAX_ITEM_NAME, required=True)
        if "verdict" in b:
            f["verdict"] = _clean_choice(b.get("verdict"), "verdict", VERDICTS, allow_null=True)
        if "note" in b:
            f["note"] = _clean_str(b.get("note"), "note", MAX_ITEM_NOTE, multiline=True)
        if creating:
            f["added_by"] = actor
        return f

    def create_place(self, b: dict[str, Any]):
        actor, is_admin = self._actor()
        fields = self._place_fields(b, None, actor, is_admin)
        items = self._items_from_body(b.get("items"), actor)
        row = self.store.create(fields, items)
        if row.get("thumbnail_url"):
            row = self._refresh_thumbnail(row) or row
        return 201, {"ok": True, "place": present_place(row)}

    def update_place(self, place_id: int, b: dict[str, Any]):
        actor, is_admin = self._actor()
        current = self.store.parent(place_id)
        if current is None:
            raise PlacesError(404, "place not found")
        fields = self._place_fields(b, current, actor, is_admin)
        row = self.store.update(place_id, fields)
        if row is None:
            raise PlacesError(404, "place not found")
        if "thumbnail_url" in fields and fields["thumbnail_url"] != current.get("thumbnail_url"):
            row = self._refresh_thumbnail(row, old_file=current.get("thumb_file")) or row
        return 200, {"ok": True, "place": present_place(row)}

    def delete_place(self, place_id: int):
        self._actor()
        row = self.store.delete(place_id)
        if row is None:
            raise PlacesError(404, "place not found")
        self._remove_thumb(row.get("thumb_file"))
        for ph in row.get("photos") or []:
            self._remove_photo_files(ph)
        return 200, {"ok": True, "deleted": place_id}

    def rate(self, place_id: int, b: dict[str, Any]):
        actor, is_admin = self._actor()
        if "rating" not in b:
            raise PlacesError(400, "rating is required (1-5 or null)")
        who = self._person(b.get("who"), actor, is_admin, "who")
        val = _clean_rating(b.get("rating"), "rating")
        row = self.store.update(place_id, {f"rating_{who}": val})
        if row is None:
            raise PlacesError(404, "place not found")
        return 200, {"ok": True, "who": who, "rating": val, "place": present_place(row)}

    def add_item(self, place_id: int, b: dict[str, Any]):
        actor, _ = self._actor()
        fields = self._item_fields(b, actor, creating=True)
        item = self.store.add_item(place_id, fields)
        if item is None:
            raise PlacesError(404, "place not found")
        place = self.store.get(place_id)
        return 201, {"ok": True, "item": present_item(item), "place": present_place(place) if place else None}

    def update_item(self, place_id: int, item_id: int, b: dict[str, Any]):
        actor, _ = self._actor()
        fields = self._item_fields(b, actor, creating=False)
        item = self.store.update_item(place_id, item_id, fields)
        if item is None:
            raise PlacesError(404, "item not found")
        place = self.store.get(place_id)
        return 200, {"ok": True, "item": present_item(item), "place": present_place(place) if place else None}

    def delete_item(self, place_id: int, item_id: int):
        self._actor()
        if not self.store.delete_item(place_id, item_id):
            raise PlacesError(404, "item not found")
        place = self.store.get(place_id)
        return 200, {"ok": True, "deleted": item_id, "place": present_place(place) if place else None}

    def _photo_extra(self, entry_id: int, b: dict[str, Any]) -> dict[str, Any]:
        return {"item_id": self._clean_item_ref(entry_id, b.get("item_id"))} if "item_id" in b else {}

    def _clean_item_ref(self, place_id: int, raw: Any) -> int | None:
        if raw is None or raw == "" or raw == "null":
            return None
        if isinstance(raw, bool):
            raise PlacesError(400, "item_id must be an item id or null")
        try:
            iid = int(str(raw).strip())
        except (TypeError, ValueError):
            raise PlacesError(400, "item_id must be an item id or null") from None
        if iid <= 0 or not self.store.item_belongs(place_id, iid):
            raise PlacesError(400, "item_id must be a dish logged at this place")
        return iid

    def order_again(self):
        self._actor()
        items = [present_loved(r) for r in self.store.loved_items()]
        return 200, {"items": items, "count": len(items)}

    # ------------------------------------------------------------ thumbnails

    def _thumb_path(self, name: str | None) -> str | None:
        if not name or not _safe_thumb_name(str(name)):
            return None
        root = os.path.realpath(self.store.thumbs_dir)
        path = os.path.realpath(os.path.join(root, str(name)))
        if os.path.dirname(path) != root:
            return None
        return path

    def _remove_thumb(self, name: str | None) -> None:
        path = self._thumb_path(name)
        if path:
            try:
                os.unlink(path)
            except OSError:
                pass

    def _refresh_thumbnail(self, row: dict[str, Any], old_file: str | None = None) -> dict[str, Any] | None:
        """Download `thumbnail_url` into the private thumbs dir; keep the remote URL if that fails."""
        pid = int(row["id"])
        url = row.get("thumbnail_url")
        new_file = None
        if url:
            new_file = self._download_thumb(pid, url)
        if old_file and old_file != new_file:
            self._remove_thumb(old_file)
        if new_file != row.get("thumb_file"):
            return self.store.update(pid, {"thumb_file": new_file})
        return row

    def _download_thumb(self, place_id: int, url: str) -> str | None:
        deadline = self.fetcher.clock() + 6.0
        _final, res, _chain, err = self.fetcher.fetch(
            url, user_agent=BROWSER_UA, accept="image/avif,image/webp,image/jpeg,image/png,image/*;q=0.8",
            allowed_types=set(IMAGE_TYPES), max_bytes=MAX_THUMB_BYTES, deadline=deadline,
        )
        if err or res is None or res.mime not in IMAGE_TYPES or not res.body:
            return None
        data = res.body
        if not _looks_like_image(data, res.mime):
            return None
        digest = hashlib.sha256(data).hexdigest()[:16]
        name = f"{place_id}-{digest}{IMAGE_TYPES[res.mime]}"
        root = self.store.thumbs_dir
        os.makedirs(root, mode=0o700, exist_ok=True)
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
            return None
        return name

    def thumbnail_file(self, place_id: int) -> tuple[int, Any]:
        """(200, (bytes, content_type)) or (status, {error})."""
        row = self.store.parent(place_id)
        if row is None:
            return 404, {"error": "place not found"}
        path = self._thumb_path(row.get("thumb_file"))
        if not path or not os.path.isfile(path):
            return 404, {"error": "no thumbnail"}
        ext = os.path.splitext(path)[1].lower()
        ctype = next((m for m, e in IMAGE_TYPES.items() if e == ext), "application/octet-stream")
        try:
            with open(path, "rb") as fh:
                data = fh.read(MAX_THUMB_BYTES + 1)
        except OSError:
            return 404, {"error": "no thumbnail"}
        return 200, (data[:MAX_THUMB_BYTES], ctype)

    # ------------------------------------------------------------ URL resolver

    def resolve_url(self, b: dict[str, Any]):
        self._actor()
        raw = b.get("url")
        if raw is None:
            raw = b.get("text")
        if not isinstance(raw, str) or not raw.strip():
            raise PlacesError(400, "url is required")
        url, hints = extract_url(raw)
        if not url:
            raise PlacesError(400, "no link found in the pasted text")
        if len(url) > MAX_URL:
            raise PlacesError(400, "url is too long")
        parts = urllib.parse.urlsplit(url)
        if parts.scheme.lower() not in ("http", "https") or not parts.hostname or parts.username or parts.password:
            raise PlacesError(400, "only public http(s) links are supported")
        try:
            self.fetcher.validate(url)
        except ValueError as e:
            msg = str(e)
            if msg.startswith("dns resolution"):
                # Offline / unknown host: still let the user save the link they pasted.
                pass
            else:
                raise PlacesError(400, "this link points to a private or unsupported address") from None
        kind = classify_url(url)
        if kind == "google_maps":
            return 200, self._resolve_maps(url, hints)
        if kind == "instagram":
            return 200, self._resolve_instagram(url, hints)
        return 200, self._resolve_web(url, hints)

    def _deadline(self) -> float:
        return self.fetcher.clock() + RESOLVE_DEADLINE_SEC

    @staticmethod
    def _response(source: str, url: str, final_url: str, fetched: bool, suggestion: dict[str, Any],
                  preview: dict[str, Any], warnings: list[str]) -> dict[str, Any]:
        sug = {k: v for k, v in suggestion.items() if v not in (None, "")}
        sug.setdefault("city", DEFAULT_CITY)
        return {
            "ok": True,
            "source": source,
            "url": url,
            "resolved_url": final_url,
            "fetched": fetched,
            "suggestion": sug,
            "preview": {k: v for k, v in preview.items() if v not in (None, "")},
            "warnings": warnings,
        }

    def _resolve_maps(self, url: str, hints: list[str]) -> dict[str, Any]:
        warnings: list[str] = []

        def is_consent(u: str) -> bool:
            return (urllib.parse.urlsplit(u).hostname or "").lower().startswith("consent.")

        final, res, chain, err = self.fetcher.fetch(url, user_agent=BROWSER_UA, deadline=self._deadline(),
                                                    stop_redirect=is_consent)
        if err:
            warnings.append(f"Couldn't load the Maps page ({err}); filled in what the link shows.")
        if is_consent(final):
            cont = (urllib.parse.parse_qs(urllib.parse.urlsplit(final).query).get("continue") or [""])[0]
            if cont:
                chain.append(cont)
                final = cont
        parsed: dict[str, Any] = {}
        for u in chain:
            for k, v in parse_maps_url(u).items():
                if k in ("lat", "lng"):
                    # The pin (!3d!4d) in later, fuller URLs beats the earlier viewport centre.
                    parsed[k] = v
                elif not parsed.get(k):
                    parsed[k] = v
        title = desc = image = None
        if res is not None:
            meta, title_tag = _parse_meta(res.body, res.content_type)
            title = _txt(meta.get("og:title") or meta.get("twitter:title") or title_tag, 300)
            desc = _txt(meta.get("og:description") or meta.get("description"), 400)
            if desc and desc.lower().startswith("find local businesses"):
                desc = None
            raw_img = meta.get("og:image") or meta.get("twitter:image")
            if raw_img and "staticmap" not in raw_img:
                image = _public_image(raw_img, final)
            # A place page's static map is centred on the pin (zoom >= 15); a search page's is centred
            # on wherever Google geolocates the requester, so it is ignored.
            zm = re.search(r"[?&;]zoom=(\d+)", raw_img or "")
            if raw_img and "lat" not in parsed and zm and int(zm.group(1)) >= 15:
                cm = _CENTER_RE.search(raw_img)
                if cm:
                    pair = _num_pair(cm.group(1), cm.group(2))
                    if pair:
                        parsed["lat"], parsed["lng"] = pair
        name = parsed.get("name")
        address = parsed.get("address")
        if title:
            t_name, _, t_addr = title.partition(" · ")
            t_name = re.sub(r"\s*-\s*Google Maps\s*$", "", t_name).strip()
            name = name or t_name or None
            address = address or (t_addr.strip() or None)
        if desc and not address and "★" not in desc:
            address = desc
        if hints:
            name = name or hints[0][:MAX_NAME]
            if not address and len(hints) > 1:
                address = hints[1]
        area, city = guess_area_city(address or "")
        if not area and name:
            area2, city2 = guess_area_city(name)
            area, city = area or area2, city or city2
        category = guess_category(desc, title, name) or None
        maps_url = _canonical_maps_url(url, final)
        suggestion = {
            "name": (name or "")[:MAX_NAME] or None,
            "area": area,
            "city": city or DEFAULT_CITY,
            "category": category,
            "maps_url": maps_url,
            "thumbnail_url": image,
            "lat": parsed.get("lat"),
            "lng": parsed.get("lng"),
        }
        preview = {"title": name or title, "description": address or desc, "image": image, "site_name": "Google Maps"}
        return self._response("google_maps", url, final, res is not None, suggestion, preview, warnings)

    def _resolve_instagram(self, url: str, hints: list[str]) -> dict[str, Any]:
        warnings: list[str] = []
        clean = clean_instagram_url(url)
        handle = None
        segs = [s for s in urllib.parse.urlsplit(url).path.split("/") if s]
        if len(segs) >= 3 and segs[1].lower() in ("reel", "p", "tv"):
            handle = segs[0]

        def is_login(u: str) -> bool:
            return "/accounts/login" in u or "/challenge" in u

        final, res, _chain, err = self.fetcher.fetch(
            clean, user_agent=PREVIEW_BOT_UA, deadline=self._deadline(), stop_redirect=is_login,
        )
        title = desc = image = caption = author = None
        if res is not None:
            meta, title_tag = _parse_meta(res.body, res.content_type)
            title = _txt(meta.get("og:title") or meta.get("twitter:title") or title_tag, 400)
            desc = _txt(meta.get("og:description") or meta.get("description"), 1200)
            image = _public_image(meta.get("og:image") or meta.get("twitter:image"), final)
        if title:
            mt = _TITLE_ON_IG_RE.match(title)
            if mt:
                author = mt.group(1).strip() or None
                caption = mt.group(2).strip().strip('"“”') or None
        if desc:
            mh = _HANDLE_FROM_DESC_RE.search(desc)
            if mh:
                handle = handle or mh.group(1)
                tail = desc[mh.end():].strip().strip('"“”').strip()
                if tail and (not caption or len(tail) > len(caption)):
                    caption = tail
            elif not caption:
                caption = desc
        fetched = res is not None and bool(title or desc or image)
        if not fetched:
            warnings.append("Instagram didn't share details for this post; the link is saved, add the name yourself.")
        if is_login(final) and not err:
            err = "login wall"
        pin_name, pin_line = _ig_place_guess(caption)
        name = pin_name or (hints[0][:MAX_NAME] if hints else None)
        area, city = guess_area_city(pin_line or caption or "")
        category = guess_category(caption, pin_line)
        suggestion = {
            "name": name,
            "area": area,
            "city": city or DEFAULT_CITY,
            "category": category,
            "instagram_url": clean,
            "thumbnail_url": image,
        }
        preview = {
            "title": author or (f"@{handle}" if handle else "Instagram"),
            "description": caption,
            "image": image,
            "site_name": "Instagram",
            "handle": handle,
            "author": author,
        }
        return self._response("instagram", url, final, fetched, suggestion, preview, warnings)

    def _resolve_web(self, url: str, hints: list[str]) -> dict[str, Any]:
        warnings: list[str] = []
        final, res, _chain, err = self.fetcher.fetch(url, user_agent=BROWSER_UA, deadline=self._deadline())
        title = desc = image = site = None
        if res is not None:
            meta, title_tag = _parse_meta(res.body, res.content_type)
            title = _txt(meta.get("og:title") or meta.get("twitter:title") or title_tag, 300)
            desc = _txt(meta.get("og:description") or meta.get("description"), 400)
            image = _public_image(meta.get("og:image") or meta.get("twitter:image"), final)
            site = _txt(meta.get("og:site_name"), 80)
        else:
            warnings.append(f"Couldn't load that page ({err or 'no preview'}).")
        # A Maps or Instagram link reached through a redirector (bit.ly etc.).
        if classify_url(final) == "google_maps" and final != url:
            return self._resolve_maps(final, hints)
        if classify_url(final) == "instagram" and final != url:
            return self._resolve_instagram(final, hints)
        name = (title or "").split(" | ")[0].split(" - ")[0].strip() or (hints[0] if hints else None)
        area, city = guess_area_city(" ".join(x for x in (title, desc) if x))
        suggestion = {
            "name": (name or "")[:MAX_NAME] or None,
            "area": area,
            "city": city or DEFAULT_CITY,
            "category": guess_category(title, desc),
            "thumbnail_url": image,
            "notes": final,
        }
        preview = {"title": title, "description": desc, "image": image, "site_name": site}
        return self._response("web", url, final, res is not None, suggestion, preview, warnings)


def _looks_like_image(data: bytes, mime: str) -> bool:
    if mime == "image/jpeg":
        return data[:3] == b"\xff\xd8\xff"
    if mime == "image/png":
        return data[:8] == b"\x89PNG\r\n\x1a\n"
    if mime == "image/gif":
        return data[:6] in (b"GIF87a", b"GIF89a")
    if mime == "image/webp":
        return data[:4] == b"RIFF" and data[8:12] == b"WEBP"
    return False


def _canonical_maps_url(original: str, final: str) -> str:
    """Keep the short share link the user pasted; drop tracking params from long links."""
    host = (urllib.parse.urlsplit(original).hostname or "").lower()
    if host in ("maps.app.goo.gl", "goo.gl"):
        p = urllib.parse.urlsplit(original)
        return urllib.parse.urlunsplit((p.scheme or "https", p.netloc, p.path, "", ""))
    p = urllib.parse.urlsplit(original)
    q = [(k, v) for k, v in urllib.parse.parse_qsl(p.query, keep_blank_values=True)
         if k not in ("g_st", "entry", "utm_source", "utm_medium", "utm_campaign", "g_ep", "shorturl", "skid")]
    return urllib.parse.urlunsplit((p.scheme, p.netloc, p.path, urllib.parse.urlencode(q), ""))


__all__ = [
    "PEOPLE", "STATUSES", "CATEGORIES", "VERDICTS", "SORTS", "PlacesStore", "PlacesService", "PlacesError",
    "SafeFetcher", "FetchResult", "extract_url", "classify_url", "parse_maps_url", "clean_instagram_url",
    "guess_area_city", "guess_category", "is_spa_path", "match_thumbnail_path", "default_db_path",
    "default_photos_dir", "match_photo_path", "match_photos_upload_path", "parse_multipart", "process_photo",
    "MAX_UPLOAD_BODY",
]
