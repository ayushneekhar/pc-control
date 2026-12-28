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
"""

from __future__ import annotations

import hashlib
import ipaddress
import json
import os
import re
import socket
import sqlite3
import ssl
import threading
import time
import urllib.parse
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
    ("activity", "Activity"),
    ("trip", "Trip"),
    ("other", "Other"),
)
CATEGORY_IDS = tuple(c for c, _ in CATEGORIES)
CATEGORY_LABELS = dict(CATEGORIES)
VERDICTS = ("loved", "good", "meh", "skip")
SORTS = ("recent", "rating", "visited", "name")
DEFAULT_CITY = "Bengaluru"
DEFAULT_CATEGORY = "other"

MAX_NAME = 120
MAX_AREA = 80
MAX_URL = 2048
MAX_NOTES = 4000
MAX_ITEM_NAME = 120
MAX_ITEM_NOTE = 500
MAX_ITEMS_PER_PLACE = 200

DEFAULT_DB_PATH = os.path.join(os.path.expanduser("~"), ".local", "state", "pc-control", "places.db")


def default_db_path() -> str:
    return (os.environ.get("PCAPI_PLACES_DB") or "").strip() or DEFAULT_DB_PATH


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
"""

PLACE_COLUMNS = (
    "name", "status", "category", "area", "city", "maps_url", "instagram_url", "thumbnail_url",
    "thumb_file", "notes", "lat", "lng", "rating_ayush", "rating_amrita", "added_by", "visited_at",
)
ITEM_COLUMNS = ("name", "verdict", "note")


class PlacesStore:
    """Thread-safe SQLite store. Callers pass already-validated column values."""

    def __init__(self, db_path: str | None = None, clock: Callable[[], float] = time.time) -> None:
        self.path = db_path or default_db_path()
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
        self._conn.executescript(SCHEMA)
        self._conn.commit()
        try:
            os.chmod(self.path, 0o600)
        except OSError:
            pass

    @property
    def thumbs_dir(self) -> str:
        return os.path.join(os.path.dirname(os.path.abspath(self.path)), "places-thumbs")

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

    # ------------------------------------------------------------ places

    def _items_for(self, conn: sqlite3.Connection, ids: list[int]) -> dict[int, list[dict[str, Any]]]:
        out: dict[int, list[dict[str, Any]]] = {i: [] for i in ids}
        if not ids:
            return out
        marks = ",".join("?" * len(ids))
        rows = conn.execute(
            f"SELECT * FROM place_items WHERE place_id IN ({marks}) ORDER BY place_id, position, id",
            ids,
        ).fetchall()
        for r in rows:
            out.setdefault(int(r["place_id"]), []).append(dict(r))
        return out

    def list_all(self) -> list[dict[str, Any]]:
        with self._lock:
            rows = [dict(r) for r in self._conn.execute("SELECT * FROM places").fetchall()]
            items = self._items_for(self._conn, [int(r["id"]) for r in rows])
        for r in rows:
            r["items"] = items.get(int(r["id"]), [])
        return rows

    def get(self, place_id: int) -> dict[str, Any] | None:
        with self._lock:
            row = self._conn.execute("SELECT * FROM places WHERE id=?", (place_id,)).fetchone()
            if row is None:
                return None
            out = dict(row)
            out["items"] = self._items_for(self._conn, [place_id]).get(place_id, [])
        return out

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
            sets = ", ".join(f"{k}=?" for k in cols)
            c.execute(
                f"UPDATE places SET {sets + ', ' if sets else ''}updated_at=? WHERE id=?",
                [fields[k] for k in cols] + [self._now(), place_id],
            )
        return self.get(place_id)

    def delete(self, place_id: int) -> dict[str, Any] | None:
        with self.tx() as c:
            row = c.execute("SELECT * FROM places WHERE id=?", (place_id,)).fetchone()
            if row is None:
                return None
            c.execute("DELETE FROM places WHERE id=?", (place_id,))
        return dict(row)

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
               "restaurants": "restaurant", "activities": "activity", "travel": "trip"}
    v = aliases.get(v, v)
    if v not in CATEGORY_IDS:
        raise PlacesError(400, f"category must be one of: {', '.join(CATEGORY_IDS)}")
    return v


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


def present_place(row: dict[str, Any]) -> dict[str, Any]:
    who = str(row.get("added_by") or "ayush")
    pid = int(row["id"])
    thumb_file = row.get("thumb_file")
    thumb = None
    if thumb_file:
        ver = os.path.splitext(str(thumb_file))[0].rsplit("-", 1)[-1][:12]
        thumb = f"/pc/api/places/{pid}/thumbnail?v={ver}"
    ra, rb = row.get("rating_ayush"), row.get("rating_amrita")
    cat = row.get("category") or DEFAULT_CATEGORY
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
        "items": [present_item(i) for i in row.get("items") or []],
    }


def _sort_score(p: dict[str, Any]) -> float:
    ra, rb = p.get("rating_ayush"), p.get("rating_amrita")
    vals = [v for v in (ra, rb) if v is not None]
    return sum(vals) / len(vals) if vals else -1.0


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
    ("trip", ("resort", "homestay", "villa", "getaway", "staycation", "hotel", "glamping", "road trip")),
    ("activity", ("museum", "trek", "hike", "bowling", "escape room", "pottery", "workshop", "go kart",
                  "go-kart", "gaming", "arcade", "amusement", "park", "concert", "comedy", "art gallery")),
    ("restaurant", ("restaurant", "dining", "bistro", "kitchen", "eatery", "biryani", "diner", "brasserie",
                    "dhaba", "thali", "trattoria", "pizzeria", "steakhouse", "sushi", "ramen")),
)


def guess_category(*texts: str | None) -> str | None:
    hay = " ".join(t for t in texts if t).lower()
    for cat, words in _CATEGORY_KEYWORDS:
        if any(re.search(r"(?<![a-z])" + re.escape(w) + r"(?:s|es)?(?![a-z])", hay) for w in words):
            return cat
    return None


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
_RATE_RE = re.compile(r"/api/places/(\d{1,19})/rate")
_ITEMS_RE = re.compile(r"/api/places/(\d{1,19})/items")
_ITEM_RE = re.compile(r"/api/places/(\d{1,19})/items/(\d{1,19})")
_THUMB_RE = re.compile(r"/api/places/(\d{1,19})/thumbnail")
_SPA_RE = re.compile(r"/(?:pc/)?places(?:/\d{1,19})?/?")


def is_spa_path(raw_path: str) -> bool:
    """`/places`, `/pc/places` and per-place deep links (`/places/12`), with or without a trailing slash."""
    return bool(raw_path) and _SPA_RE.fullmatch(raw_path) is not None


def match_thumbnail_path(path: str) -> int | None:
    m = _THUMB_RE.fullmatch(path or "")
    return int(m.group(1)) if m else None


def is_places_path(path: str) -> bool:
    return path == "/api/places" or path.startswith("/api/places/")


class PlacesService:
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
        raise PlacesError(403, "Forbidden: not part of the shared places logbook")

    def _person(self, raw: Any, actor: str, is_admin: bool, field: str) -> str:
        if raw is None or raw == "":
            return actor
        who = str(raw).strip().lower()
        if who not in PEOPLE:
            raise PlacesError(400, f"{field} must be one of: {', '.join(PEOPLE)}")
        if who != actor and not is_admin:
            raise PlacesError(403, f"Forbidden: only an admin can set {field} for someone else")
        return who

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

        def match(p: dict[str, Any], *, skip: str = "") -> bool:
            if status and skip != "status" and p["status"] != status:
                return False
            if added_by and skip != "added_by" and p["added_by"] != added_by:
                return False
            if category and skip != "category" and p["category"] != category:
                return False
            if area and skip != "area" and (p.get("area") or "").lower() != area:
                return False
            if query:
                hay = " ".join(
                    [p["name"], p.get("area") or "", p.get("city") or "", p.get("notes") or "",
                     p["category_label"]] + [i["name"] for i in p["items"]]
                ).lower()
                if query not in hay:
                    return False
            return True

        places = [p for p in everything if match(p)]
        if sort == "name":
            places.sort(key=lambda p: (p["name"].lower(), -p["id"]))
        elif sort == "rating":
            places.sort(key=lambda p: (-_sort_score(p), -p["updated_at"], -p["id"]))
        elif sort == "visited":
            places.sort(key=lambda p: (p.get("visited_at") or "", p["updated_at"], p["id"]), reverse=True)
        else:
            places.sort(key=lambda p: (p["created_at"], p["id"]), reverse=True)

        by_status = [p for p in everything if match(p, skip="status")]
        by_person = [p for p in everything if match(p, skip="added_by")]
        by_cat = [p for p in everything if match(p, skip="category")]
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
            "categories": [
                {"id": cid, "label": label, "count": sum(1 for p in by_cat if p["category"] == cid)}
                for cid, label in CATEGORIES
            ],
            "people": [{"id": k, "name": v} for k, v in PEOPLE.items()],
            "counts": {
                "all": len(by_status),
                "want_to_go": sum(1 for p in by_status if p["status"] == "want_to_go"),
                "visited": sum(1 for p in by_status if p["status"] == "visited"),
                "ayush": sum(1 for p in by_person if p["added_by"] == "ayush"),
                "amrita": sum(1 for p in by_person if p["added_by"] == "amrita"),
                "total": len(everything),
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
        if "added_by" in b or creating:
            who = self._person(b.get("added_by"), actor, is_admin, "added_by")
            if current is not None and who != current.get("added_by") and not is_admin:
                raise PlacesError(403, "Forbidden: only an admin can change who added a place")
            f["added_by"] = who
        # Ratings: own column freely, partner's column only for admins (unchanged values are ignored
        # so a client can PATCH back a whole place object).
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
        current = self.store.get(place_id)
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
        row = self.store.get(place_id)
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
]
