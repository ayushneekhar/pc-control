"""Shared Activities scrapbook ("Little Adventures") for Ayush & Amrita: `/pc/api/activities/*`.

The third sibling of `places.py` and `movies.py`. One SQLite file (`~/.local/share/pc-control/activities.db`,
chmod 600, WAL, `PCAPI_ACTIVITIES_DB` overrides) with photos beside it in `activities_photos/`. Identity, per-person
ratings, board positions, comments and photos follow the same rules as Places (`places.PhotoLogbook`).

`migrate_from_places` is the one-time move of the outings that used to be saved as places. `scrapbook_summary` is the
`GET /pc/api/scrapbook/summary` payload behind the Home card, covering all three boards.
"""

from __future__ import annotations

import os
import re
import shutil
import secrets
import sqlite3
import threading
import time
from typing import Any, Callable

from movies import poster_proxy_url
import places as _p
from places import PEOPLE, PlacesError

STATUSES = ("idea", "done")
KINDS: tuple[tuple[str, str], ...] = (("out", "Out"), ("home", "At home"), ("class", "Class"), ("trip", "Trip"))
EFFORTS: tuple[tuple[str, str], ...] = (("easy", "Easy"), ("planning", "Some planning"), ("big", "Big one"))
DURATIONS: tuple[tuple[str, str], ...] = (("short", "Under 2 h"), ("half_day", "Half day"), ("full_day", "Full day"))
SETTINGS: tuple[tuple[str, str], ...] = (("indoor", "Indoor"), ("outdoor", "Outdoor"), ("either", "Either"))
BUDGETS: tuple[tuple[str, str], ...] = (("free", "Free"), ("low", "₹"), ("mid", "₹₹"), ("high", "₹₹₹"))
SORTS = ("recent", "rating", "done", "title")

MAX_TITLE = 160
MAX_VENUE = 120

DEFAULT_DB_PATH = os.path.join(os.path.expanduser("~"), ".local", "share", "pc-control", "activities.db")


def _ids(options: tuple[tuple[str, str], ...]) -> tuple[str, ...]:
    return tuple(k for k, _ in options)


def default_db_path() -> str:
    return (os.environ.get("PCAPI_ACTIVITIES_DB") or "").strip() or DEFAULT_DB_PATH


def default_photos_dir(db_path: str) -> str:
    env = (os.environ.get("PCAPI_ACTIVITIES_PHOTOS_DIR") or "").strip()
    return env or os.path.join(os.path.dirname(os.path.abspath(db_path)), "activities_photos")


# ---------------------------------------------------------------- store

SCHEMA = """
CREATE TABLE IF NOT EXISTS activities (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  title TEXT NOT NULL,
  status TEXT NOT NULL DEFAULT 'idea' CHECK (status IN ('idea','done')),
  kind TEXT NOT NULL DEFAULT 'out' CHECK (kind IN ('out','home','class','trip')),
  effort TEXT NOT NULL DEFAULT 'easy' CHECK (effort IN ('easy','planning','big')),
  duration TEXT CHECK (duration IS NULL OR duration IN ('short','half_day','full_day')),
  setting TEXT NOT NULL DEFAULT 'either' CHECK (setting IN ('indoor','outdoor','either')),
  budget TEXT CHECK (budget IS NULL OR budget IN ('free','low','mid','high')),
  venue TEXT,
  area TEXT,
  maps_url TEXT,
  link_url TEXT,
  notes TEXT,
  done_at TEXT,
  rating_ayush INTEGER CHECK (rating_ayush IS NULL OR rating_ayush BETWEEN 1 AND 5),
  rating_amrita INTEGER CHECK (rating_amrita IS NULL OR rating_amrita BETWEEN 1 AND 5),
  do_again INTEGER CHECK (do_again IS NULL OR do_again IN (0,1)),
  pinned INTEGER NOT NULL DEFAULT 0,
  board_x REAL,
  board_y REAL,
  added_by TEXT NOT NULL CHECK (added_by IN ('ayush','amrita')),
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_activities_latest
  ON activities(status, COALESCE(done_at, '') DESC, updated_at DESC, id DESC);
CREATE INDEX IF NOT EXISTS idx_activities_status ON activities(status, updated_at);
CREATE TABLE IF NOT EXISTS activity_photos (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  activity_id INTEGER NOT NULL REFERENCES activities(id) ON DELETE CASCADE,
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
CREATE INDEX IF NOT EXISTS idx_activity_photos_activity ON activity_photos(activity_id, position, id);
CREATE INDEX IF NOT EXISTS idx_activity_photos_cover ON activity_photos(activity_id, is_cover DESC, position, id);
CREATE TABLE IF NOT EXISTS activity_comments (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  activity_id INTEGER NOT NULL REFERENCES activities(id) ON DELETE CASCADE,
  body TEXT NOT NULL,
  added_by TEXT NOT NULL CHECK (added_by IN ('ayush','amrita')),
  created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_activity_comments_activity ON activity_comments(activity_id, id);
-- Which place became which activity, so an interrupted move never copies a place twice.
CREATE TABLE IF NOT EXISTS activity_migrations (
  place_id INTEGER PRIMARY KEY,
  activity_id INTEGER NOT NULL
);
"""

ACTIVITY_COLUMNS = (
    "title", "status", "kind", "effort", "duration", "setting", "budget", "venue", "area", "maps_url", "link_url",
    "notes", "done_at", "rating_ayush", "rating_amrita", "do_again", "pinned", "board_x", "board_y", "added_by",
)


class ActivitiesStore(_p.PhotoStore):
    SCHEMA = SCHEMA
    TABLE = "activities"
    ENTRY = "activity"
    CHILDREN = (("photos", "position, id"), ("comments", "id"))

    def __init__(self, db_path: str | None = None, clock: Callable[[], float] = time.time,
                 photos_dir: str | None = None) -> None:
        super().__init__(db_path or default_db_path(), clock)
        self.photos_dir = photos_dir or default_photos_dir(self.path)

    def get(self, activity_id: int) -> dict[str, Any] | None:
        return next(iter(self._entries(activity_id)), None)

    def create(self, fields: dict[str, Any]) -> dict[str, Any]:
        now = self._now()
        with self.tx() as c:
            aid = self._insert(c, {**{k: fields[k] for k in ACTIVITY_COLUMNS if k in fields},
                                   "created_at": now, "updated_at": now})
        return self.get(aid) or {}

    @staticmethod
    def _insert(conn: sqlite3.Connection, row: dict[str, Any]) -> int:
        cur = conn.execute(
            f"INSERT INTO activities ({', '.join(row)}) VALUES ({', '.join('?' * len(row))})", list(row.values()))
        return int(cur.lastrowid)

    def update(self, activity_id: int, fields: dict[str, Any]) -> dict[str, Any] | None:
        cols = [c for c in ACTIVITY_COLUMNS if c in fields]
        with self.tx() as c:
            if not self._exists(c, activity_id):
                return None
            sets = [f"{k}=?" for k in cols]
            vals: list[Any] = [fields[k] for k in cols]
            if not cols or any(k not in _p.BOARD_COLUMNS for k in cols):
                sets.append("updated_at=?")
                vals.append(self._now())
            c.execute(f"UPDATE activities SET {', '.join(sets)} WHERE id=?", vals + [activity_id])
        return self.get(activity_id)

    def delete(self, activity_id: int) -> dict[str, Any] | None:
        with self.tx() as c:
            rows = self._entries(activity_id)
            if not rows:
                return None
            c.execute("DELETE FROM activities WHERE id=?", (activity_id,))
        return rows[0]


# ---------------------------------------------------------------- presentation


def present_activity(row: dict[str, Any]) -> dict[str, Any]:
    who = str(row.get("added_by") or "ayush")
    ra, rb = row.get("rating_ayush"), row.get("rating_amrita")
    photos = [_p.present_photo(ph, "activities", "activity_id") for ph in row.get("photos") or []]
    cover = next((ph for ph in photos if ph["is_cover"]), photos[0] if photos else None)
    again = row.get("do_again")
    return {
        "id": int(row["id"]),
        "title": row["title"],
        "status": row["status"],
        "kind": row["kind"],
        "kind_label": dict(KINDS)[row["kind"]],
        "effort": row["effort"],
        "duration": row.get("duration"),
        "setting": row["setting"],
        "budget": row.get("budget"),
        "venue": row.get("venue"),
        "area": row.get("area"),
        "maps_url": row.get("maps_url"),
        "link_url": row.get("link_url"),
        "notes": row.get("notes"),
        "done_at": row.get("done_at"),
        "rating_ayush": ra,
        "rating_amrita": rb,
        "rating_avg": _p._rating_avg(ra, rb),
        "do_again": None if again is None else bool(again),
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
        "cover_photo_id": cover["id"] if cover else None,
        "cover_url": cover["url"] if cover else None,
        "cover_thumb_url": cover["thumb_url"] if cover else None,
    }


# ---------------------------------------------------------------- guesses

_KIND_WORDS: tuple[tuple[str, tuple[str, ...]], ...] = (
    ("class", ("workshop", "class", "pottery", "course", "lesson", "masterclass")),
    ("home", ("at home", "board game", "jigsaw", "puzzle", "bake", "cook together", "game night", "movie night")),
    ("trip", ("resort", "homestay", "villa", "getaway", "staycation", "hotel", "glamping", "road trip", "weekend trip")),
    ("out", ("museum", "trek", "hike", "bowling", "escape room", "go kart", "go-kart", "arcade", "amusement", "park",
             "concert", "comedy", "art gallery", "zoo", "planetarium", "aquarium")),
)
_SETTING_WORDS: tuple[tuple[str, tuple[str, ...]], ...] = (
    ("indoor", ("museum", "planetarium", "aquarium", "aqua world", "escape room", "bowling", "arcade", "art gallery",
                "pottery", "studio", "board game", "jigsaw", "puzzle", "bake", "at home")),
    ("outdoor", ("park", "trek", "hike", "trail", "lake", "beach", "garden", "picnic", "camping", "glamping",
                 "kayaking", "cycling", "zoo", "road trip")),
)


def guess_kind(*texts: str | None) -> str | None:
    return _p.guess_keyword(_KIND_WORDS, *texts)


def guess_setting(*texts: str | None) -> str | None:
    return _p.guess_keyword(_SETTING_WORDS, *texts)


def _headline(caption: str | None) -> str | None:
    """The first real line of a reel caption, as a title the user can edit."""
    for line in (caption or "").splitlines():
        line = re.sub(r"#\w+", "", line).strip(" \t.·|-–—")
        if re.search(r"\w{3}", line):
            return line if len(line) <= 80 else line[:80].rsplit(" ", 1)[0] + "…"
    return None


# ---------------------------------------------------------------- service

_ENTRY_RE = re.compile(r"/api/activities/(\d{1,19})")
_COMMENTS_RE = re.compile(r"/api/activities/(\d{1,19})/comments")
_COMMENT_RE = re.compile(r"/api/activities/(\d{1,19})/comments/(\d{1,19})")
_PHOTOS_RE = re.compile(r"/api/activities/(\d{1,19})/photos")
_PHOTO_RE = re.compile(r"/api/activities/(\d{1,19})/photos/(\d{1,19})")

SUMMARY_PATH = "/api/scrapbook/summary"
_WRONG_METHOD = (405, {"error": "method not allowed"})


def is_activities_path(path: str) -> bool:
    return path == "/api/activities" or path.startswith("/api/activities/")


def match_photo_path(path: str) -> tuple[int, int] | None:
    m = _PHOTO_RE.fullmatch(path or "")
    return (int(m.group(1)), int(m.group(2))) if m else None


def match_photos_upload_path(path: str) -> int | None:
    m = _PHOTOS_RE.fullmatch(path or "")
    return int(m.group(1)) if m else None


def _id(raw: str) -> int:
    v = int(raw)
    if not 0 < v <= 2**62:
        raise PlacesError(404, "activity not found")
    return v


class ActivitiesService(_p.PhotoLogbook):
    NOUN = "activity"

    def __init__(
        self,
        store: ActivitiesStore | None = None,
        fetcher: _p.SafeFetcher | None = None,
        clock: Callable[[], float] = time.time,
        principal_fn: Callable[[], Any] | None = None,
    ) -> None:
        self._store = store
        self._store_lock = threading.Lock()
        self.clock = clock
        self._principal_fn = principal_fn or (
            _p._auth_users_mod.get_current_principal if _p._auth_users_mod is not None else (lambda: None)
        )
        # Only its link resolver is used; it never opens a places database.
        self._links = _p.PlacesService(fetcher=fetcher, clock=clock, principal_fn=self._principal_fn)

    @property
    def store(self) -> ActivitiesStore:  # type: ignore[override]
        if self._store is None:
            with self._store_lock:
                if self._store is None:
                    self._store = ActivitiesStore(clock=self.clock)
        return self._store

    def _present(self, row: dict[str, Any]) -> dict[str, Any]:
        return present_activity(row)

    # ------------------------------------------------------------ routing

    def route(self, method: str, path: str, body: dict[str, Any] | None, qs: dict[str, list[str]] | None):
        """Return (status, payload) for `/api/activities*` paths, else None."""
        if not is_activities_path(path):
            return None
        m = "GET" if method.upper() == "HEAD" else method.upper()
        try:
            return self._dispatch(m, path, body if isinstance(body, dict) else {}, qs or {})
        except PlacesError as e:
            return e.status, {"error": e.message}
        except sqlite3.Error as e:
            return 500, {"error": f"activities database error: {type(e).__name__}"}

    def _dispatch(self, m: str, path: str, b: dict[str, Any], q: dict[str, list[str]]):
        if path == "/api/activities":
            if m == "GET":
                return self.list_activities(q)
            return self.create_activity(b) if m == "POST" else _WRONG_METHOD
        if path == "/api/activities/resolve":
            return self.resolve(b) if m == "POST" else _WRONG_METHOD
        mt = _COMMENTS_RE.fullmatch(path)
        if mt:
            return self.add_comment(_id(mt.group(1)), b) if m == "POST" else _WRONG_METHOD
        mt = _COMMENT_RE.fullmatch(path)
        if mt:
            return self.delete_comment(_id(mt.group(1)), _id(mt.group(2))) if m == "DELETE" else _WRONG_METHOD
        mt = _PHOTOS_RE.fullmatch(path)
        if mt:
            if m == "GET":
                return self.list_photos(_id(mt.group(1)))
            # Photos arrive as multipart, which the HTTP layer hands straight to upload_photos().
            return (415, {"error": "send photos as multipart/form-data"}) if m == "POST" else _WRONG_METHOD
        mt = _PHOTO_RE.fullmatch(path)
        if mt:
            aid, phid = _id(mt.group(1)), _id(mt.group(2))
            if m == "PATCH":
                return self.update_photo(aid, phid, b)
            if m == "DELETE":
                return self.delete_photo(aid, phid)
            return (406, {"error": "photo bytes are served by the HTTP layer"}) if m == "GET" else _WRONG_METHOD
        mt = _ENTRY_RE.fullmatch(path)
        if mt:
            aid = _id(mt.group(1))
            if m == "GET":
                return self.get_activity(aid)
            if m == "PATCH":
                return self.update_activity(aid, b)
            return self.delete_activity(aid) if m == "DELETE" else _WRONG_METHOD
        return 404, {"error": "not found"}

    # ------------------------------------------------------------ list / read

    def list_activities(self, qs: dict[str, list[str]]):
        self._actor()

        def choice(key: str, options: tuple[str, ...]) -> str:
            v = str((qs.get(key) or [""])[0] or "").strip().lower()
            if v in ("", "all"):
                return ""
            if v not in options:
                raise PlacesError(400, f"{key} must be one of: all, {', '.join(options)}")
            return v

        want = {
            "status": choice("status", STATUSES),
            "added_by": choice("added_by", tuple(PEOPLE)),
            "kind": choice("kind", _ids(KINDS)),
            "effort": choice("effort", _ids(EFFORTS)),
            "duration": choice("duration", _ids(DURATIONS)),
            "setting": choice("setting", _ids(SETTINGS)),
            "budget": choice("budget", _ids(BUDGETS)),
        }
        query = str((qs.get("q") or [""])[0]).strip().lower()[:120]
        sort = choice("sort", SORTS) or "recent"
        everything = [present_activity(r) for r in self.store.list_all()]

        def matches_search(p: dict[str, Any]) -> bool:
            hay = [p["title"], p["venue"] or "", p["area"] or "", p["notes"] or "", p["kind_label"],
                   *(ph["caption"] or "" for ph in p["photos"]), *(c["body"] for c in p["comments"])]
            return query in " ".join(hay).lower()

        candidates = [p for p in everything if matches_search(p)] if query else everything

        found = _p._matching(candidates, want)
        found.sort(key=lambda p: (p["created_at"], p["id"]), reverse=True)
        if sort == "title":
            found.sort(key=lambda p: p["title"].casefold())
        elif sort == "rating":
            found.sort(key=lambda p: -_p._sort_score(p))
        elif sort == "done":
            found.sort(key=lambda p: p["done_at"] or "", reverse=True)
        found.sort(key=lambda p: not p["pinned"])

        def facet(key: str, options: tuple[tuple[str, str], ...]) -> list[dict[str, Any]]:
            return _p._facet(_p._matching(candidates, want, key) if want[key] else found, key, options)

        by_status = _p._matching(candidates, want, "status") if want["status"] else found
        by_person = _p._matching(candidates, want, "added_by") if want["added_by"] else found
        meta = {
            "kinds": facet("kind", KINDS),
            "efforts": facet("effort", EFFORTS),
            "durations": facet("duration", DURATIONS),
            "settings": facet("setting", SETTINGS),
            "budgets": facet("budget", BUDGETS),
            "people": [{"id": k, "name": v} for k, v in PEOPLE.items()],
            "counts": {
                "all": len(by_status),
                "idea": sum(p["status"] == "idea" for p in by_status),
                "done": sum(p["status"] == "done" for p in by_status),
                "ayush": sum(p["added_by"] == "ayush" for p in by_person),
                "amrita": sum(p["added_by"] == "amrita" for p in by_person),
                "total": len(everything),
                "pinned": sum(p["pinned"] for p in everything),
                "photos": sum(p["photo_count"] for p in everything),
            },
        }
        return 200, {"activities": found, "meta": meta}

    def get_activity(self, activity_id: int):
        self._actor()
        entry = self._entry(activity_id)
        if entry is None:
            raise PlacesError(404, "activity not found")
        return 200, {"activity": entry}

    # ------------------------------------------------------------ writes

    def _activity_fields(self, b: dict[str, Any], current: dict[str, Any] | None, actor: str,
                         is_admin: bool) -> dict[str, Any]:
        f: dict[str, Any] = {}
        creating = current is None
        if creating or "title" in b:
            f["title"] = _p._clean_str(b.get("title"), "title", MAX_TITLE, required=True)
        for key, options, default in (("status", STATUSES, "idea"), ("kind", _ids(KINDS), "out"),
                                      ("effort", _ids(EFFORTS), "easy"), ("setting", _ids(SETTINGS), "either")):
            if creating or key in b:
                f[key] = _p._clean_choice(b.get(key) or (default if creating else None), key, options)
        for key, options in (("duration", _ids(DURATIONS)), ("budget", _ids(BUDGETS))):
            if key in b:
                f[key] = _p._clean_choice(b.get(key), key, options, allow_null=True)
        if "venue" in b:
            f["venue"] = _p._clean_str(b.get("venue"), "venue", MAX_VENUE)
        if "area" in b:
            f["area"] = _p._clean_str(b.get("area"), "area", _p.MAX_AREA)
        for key in ("maps_url", "link_url"):
            if key in b:
                url = _p._clean_url(b.get(key), key)
                f[key] = _p.clean_instagram_url(url) if url else None
        if "notes" in b:
            f["notes"] = _p._clean_str(b.get("notes"), "notes", _p.MAX_NOTES, multiline=True)
        if "pinned" in b:
            f["pinned"] = int(_p._clean_bool(b.get("pinned"), "pinned"))
        if "do_again" in b:
            again = b.get("do_again")
            f["do_again"] = None if again is None else int(_p._clean_bool(again, "do_again"))
        f.update(self._board_fields(b))
        f.update(self._added_by_field(b, current, actor, is_admin))
        f.update(self._rating_fields(b, current, actor, is_admin))
        if "done_at" in b:
            f["done_at"] = _p._clean_date(b.get("done_at"), "done_at")
        # Becoming done stamps today unless a date was given; an idea has no date and no "do it again".
        old_status = (current or {}).get("status")
        if (f.get("status") or old_status) == "done":
            if old_status != "done" and not f.get("done_at"):
                f["done_at"] = _p._today(self.clock)
        elif creating or f.keys() & {"status", "done_at", "do_again"}:
            f["done_at"] = f["do_again"] = None
        return f

    def create_activity(self, b: dict[str, Any]):
        actor, is_admin = self._actor()
        row = self.store.create(self._activity_fields(b, None, actor, is_admin))
        return 201, {"ok": True, "activity": present_activity(row)}

    def update_activity(self, activity_id: int, b: dict[str, Any]):
        actor, is_admin = self._actor()
        current = self.store.parent(activity_id)
        row = self.store.update(activity_id, self._activity_fields(b, current, actor, is_admin)) if current else None
        if row is None:
            raise PlacesError(404, "activity not found")
        return 200, {"ok": True, "activity": present_activity(row)}

    def delete_activity(self, activity_id: int):
        self._actor()
        row = self.store.delete(activity_id)
        if row is None:
            raise PlacesError(404, "activity not found")
        for ph in row["photos"]:
            self._remove_photo_files(ph)
        return 200, {"ok": True, "deleted": activity_id}

    # ------------------------------------------------------------ resolver

    def resolve(self, b: dict[str, Any]):
        """Details for a pasted link (Maps, Instagram, any page) or a plain line of text. Nothing is saved."""
        self._actor()
        raw = b.get("url") or b.get("text")
        if not isinstance(raw, str) or not raw.strip():
            raise PlacesError(400, "paste a link or type an idea")
        raw = raw.strip()
        if _p.extract_url(raw)[0] is None:
            title, _, rest = raw.partition("\n")
            suggestion = {"title": title.strip()[:MAX_TITLE], "notes": rest.strip()[:_p.MAX_NOTES],
                          "kind": guess_kind(raw), "setting": guess_setting(raw)}
            return 200, {"ok": True, "source": "text", "url": None, "fetched": False,
                         "suggestion": {k: v for k, v in suggestion.items() if v}, "preview": {}, "warnings": []}
        code, res = self._links.resolve_url({"url": raw})
        found, preview = res["suggestion"], res["preview"]
        about = (found.get("name"), preview.get("title"), preview.get("description"))
        maps = res["source"] == "google_maps"
        title = found.get("name") or (_headline(preview.get("description")) if res["source"] == "instagram" else None)
        area, city = found.get("area"), found.get("city")
        suggestion = {
            "title": title,
            "kind": guess_kind(*about),
            "setting": guess_setting(*about),
            "venue": title if maps else None,
            "area": _area_line(area, city),
            "maps_url": found.get("maps_url"),
            "link_url": None if maps else found.get("instagram_url") or res["resolved_url"],
        }
        return code, {**res, "suggestion": {k: v for k, v in suggestion.items() if v}}


def _area_line(area: str | None, city: str | None) -> str | None:
    """Activities have one location line, so the city is only named when it isn't home."""
    parts = [area, city if city and city != _p.DEFAULT_CITY else None]
    return ", ".join(p for p in parts if p)[:_p.MAX_AREA] or None


# ---------------------------------------------------------------- one-time move out of Places

# Outings saved before Activities existed. Lokaranjan was filed under "other", so it is matched by name.
_MIGRATED_NAMES = ("nimhans brain museum", "jawaharlal nehru planetarium", "cubbon park", "lokaranjan aqua world")


def _is_outing(place: dict[str, Any]) -> bool:
    return (place.get("category") in _p.RETIRED_CATEGORIES
            or str(place.get("name") or "").strip().casefold().startswith(_MIGRATED_NAMES))


def _as_activity(place: dict[str, Any]) -> dict[str, Any]:
    name, done = place["name"], place["status"] == "visited"
    area = _area_line(place.get("area"), place.get("city"))
    away = bool(place.get("city")) and place["city"] != _p.DEFAULT_CITY
    dishes = ", ".join(i["name"] for i in place.get("items") or [])
    notes = "\n".join(x for x in (place.get("notes"), dishes) if x) or None
    return {
        "title": name, "status": "done" if done else "idea",
        "kind": "trip" if away or place.get("category") == "trip" else guess_kind(name) or "out",
        "setting": guess_setting(name) or "either",
        "area": area, "maps_url": place.get("maps_url"), "link_url": place.get("instagram_url"), "notes": notes,
        "done_at": place.get("visited_at") if done else None,
        "rating_ayush": place.get("rating_ayush"), "rating_amrita": place.get("rating_amrita"),
        "pinned": int(place.get("pinned") or 0), "added_by": place["added_by"],
        "created_at": place["created_at"], "updated_at": place["updated_at"],
    }


def _copy_photos(place: dict[str, Any], places: _p.PlacesService, svc: ActivitiesService) -> list[dict[str, Any]]:
    """Copy a place's photo files under new names; rows whose files are already gone are skipped."""
    out = []
    os.makedirs(svc.store.photos_dir, mode=0o700, exist_ok=True)
    for ph in place.get("photos") or []:
        paths = [places._photo_path(ph.get(k)) for k in ("filename", "thumb_filename")]
        if not all(p and os.path.isfile(p) for p in paths):
            continue
        stem = f"{place['id']}-{secrets.token_hex(8)}"
        names = (f"{stem}.webp", f"{stem}-t.webp")
        for src, name in zip(paths, names):
            dst = os.path.join(svc.store.photos_dir, name)
            shutil.copyfile(str(src), dst)
            os.chmod(dst, 0o600)
        out.append({**{k: ph.get(k) for k in ("uploaded_by", "caption", "is_cover", "position", "width", "height",
                                              "taken_at", "created_at")},
                    "filename": names[0], "thumb_filename": names[1]})
    return out


def migrate_from_places(places: _p.PlacesService, svc: ActivitiesService) -> list[str]:
    """Move outings from the Places logbook to Activities, once. Returns the titles moved by this call.

    Each place is copied (with its photos and comments) and committed before it is deleted from Places, and the
    copy is remembered, so a crash halfway is finished by the next start without duplicates.
    """
    store = svc.store
    with store._lock:
        if int(store._conn.execute("PRAGMA user_version").fetchone()[0]) >= 1:
            return []
    moved = []
    for place in sorted(filter(_is_outing, places.store.list_all()), key=lambda r: int(r["id"])):
        pid = int(place["id"])
        with store._lock:
            known = store._conn.execute("SELECT 1 FROM activity_migrations WHERE place_id=?", (pid,)).fetchone()
        if known is None:
            photos = _copy_photos(place, places, svc)
            with store.tx() as c:
                aid = store._insert(c, _as_activity(place))
                for table, rows in (("activity_photos", photos), ("activity_comments", [
                        {k: cm[k] for k in ("body", "added_by", "created_at")} for cm in place.get("comments") or []])):
                    for r in rows:
                        r = {"activity_id": aid, **r}
                        c.execute(f"INSERT INTO {table} ({', '.join(r)}) VALUES ({', '.join('?' * len(r))})",
                                  list(r.values()))
                c.execute("INSERT INTO activity_migrations (place_id, activity_id) VALUES (?, ?)", (pid, aid))
        places.delete_place(pid)
        moved.append(str(place["name"]))
    with store.tx() as c:
        c.execute("PRAGMA user_version = 1")
    return moved


# ---------------------------------------------------------------- all three boards at a glance


def _board_summary(store: _p.LogbookStore, done: str, date: str) -> sqlite3.Row:
    """One snapshot per board. Only the latest card's cover and last comment are needed."""
    table, key = store.TABLE, f"{store.ENTRY}_id"
    if table == "movies":
        fields = "title, year, poster_url"
        cover = "NULL"
    else:
        fields = "name, area, thumb_file, thumbnail_url" if table == "places" else "title, area"
        cover = (f"(SELECT id FROM {store.ENTRY}_photos WHERE {key}=latest.id "
                 "ORDER BY is_cover DESC, position, id LIMIT 1)")
    with store._lock:
        return store._conn.execute(f"""
            SELECT counts.*, latest.*, {cover} AS cover_id, c.body, c.added_by AS commenter
            FROM (SELECT COUNT(*) AS total, COUNT(*) FILTER (WHERE status=?) AS finished FROM {table}) counts
            LEFT JOIN (
                SELECT id, {date} AS day, updated_at, added_by, {fields}
                FROM {table} WHERE status=?
                ORDER BY COALESCE({date}, '') DESC, updated_at DESC, id DESC LIMIT 1
            ) latest ON 1
            LEFT JOIN {store.ENTRY}_comments c ON c.id = (
                SELECT id FROM {store.ENTRY}_comments WHERE {key}=latest.id ORDER BY id DESC LIMIT 1
            )
        """, (done, done)).fetchone()


def scrapbook_summary(places: _p.PlacesService, movies: Any, svc: ActivitiesService) -> tuple[int, dict[str, Any]]:
    """`{places, movies, activities: {wanted, done}, latest}`; `latest` is the newest finished memory, or None."""
    boards = (
        ("places", places, "visited", "visited_at", "Visited"),
        ("movies", movies, "watched", "watched_at", "Watched"),
        ("activities", svc, "done", "done_at", "Did it"),
    )
    out: dict[str, Any] = {"latest": None}
    newest: tuple[str, int] | None = None
    try:
        svc._actor()
        for board, service, done, date, verb in boards:
            row = _board_summary(service.store, done, date)
            out[board] = {"wanted": row["total"] - row["finished"], "done": row["finished"]}
            if row["id"] is None:
                continue
            key = (row["day"] or "", row["updated_at"])
            if newest is not None and key <= newest:
                continue
            newest = key
            thumb = None
            if board == "movies":
                thumb = poster_proxy_url(row["poster_url"])
                where = str(row["year"]) if row["year"] else None
            else:
                where = row["area"]
                if row["cover_id"]:
                    thumb = _p.photo_urls(row["id"], row["cover_id"], board)[1]
                elif board == "places":
                    thumb = _p._cached_thumb_url(row["id"], row["thumb_file"]) or row["thumbnail_url"]
            who, commenter = row["added_by"], row["commenter"]
            out["latest"] = {
                "board": board, "id": row["id"],
                "title": row["name"] if board == "places" else row["title"],
                "subtitle": " · ".join(x for x in (verb, where) if x),
                "thumb_url": thumb, "by": who, "by_name": PEOPLE.get(who, who.title()),
                "at": row["updated_at"], "date": row["day"] or None,
                "comment": {"body": row["body"], "by_name": PEOPLE.get(commenter, commenter.title())}
                if commenter else None,
            }
    except PlacesError as e:
        return e.status, {"error": e.message}
    except sqlite3.Error as e:
        return 500, {"error": f"scrapbook database error: {type(e).__name__}"}
    return 200, out
