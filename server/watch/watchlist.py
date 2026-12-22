"""Thread-safe per-user Watchlist / My List JSON store with stat-validated caching."""

import json
import os
import tempfile
import threading
import time

try:
    import auth_users as _auth_users_mod
except ImportError:  # pragma: no cover
    _auth_users_mod = None

from .helpers import _clip, _safe_int, _vote_avg, _watchlist_key


class WatchlistStore:
    """Thread-safe per-user JSON persistence for My List / Watchlist items.

    Schema: `{"users": {"ayush": [...], "amrita": [...]}}`.
    Seamlessly migrates legacy flat `{"items": [...]}` payloads under `"ayush"`.
    """

    DEFAULT_USER = "ayush"

    def __init__(self, path=None):
        home = os.path.expanduser("~")
        self.path = path or os.environ.get(
            "PCAPI_WATCHLIST_FILE",
            os.path.join(home, ".local", "state", "pc-control", "watchlist.json"),
        )
        self._lock = threading.Lock()
        # (stat_sig, by_user_dict) where stat_sig is (mtime_ns, size) or None when missing
        self._cache_sig = None
        self._cache_data = None

    @classmethod
    def _resolve_user(cls, user=None):
        if user is not None and str(user).strip():
            return str(user).strip().lower()
        if _auth_users_mod is not None:
            return str(_auth_users_mod.get_active_jellyfin_user(cls.DEFAULT_USER) or cls.DEFAULT_USER).strip().lower() or cls.DEFAULT_USER
        return cls.DEFAULT_USER

    @staticmethod
    def _clean_items(raw_items):
        if not isinstance(raw_items, list):
            return []
        return [x for x in raw_items if isinstance(x, dict) and _safe_int(x.get("id"))]

    def _stat_sig(self):
        try:
            st = os.stat(self.path)
            return (st.st_mtime_ns, st.st_size)
        except OSError:
            return None

    def _read_all_locked(self):
        sig = self._stat_sig()
        if sig is None:
            self._cache_sig = None
            self._cache_data = None
            return {}
        if self._cache_data is not None and self._cache_sig == sig:
            return {u: list(items) for u, items in self._cache_data.items()}
        try:
            with open(self.path, "r", encoding="utf-8") as f:
                data = json.load(f)
        except (FileNotFoundError, ValueError, OSError):
            self._cache_sig = None
            self._cache_data = None
            return {}
        if not isinstance(data, dict):
            self._cache_sig = sig
            self._cache_data = {}
            return {}
        if isinstance(data.get("users"), dict):
            out = {}
            for uname, raw_list in data["users"].items():
                key = str(uname or "").strip().lower()
                if key:
                    out[key] = self._clean_items(raw_list)
        else:
            # Legacy flat schema migration: migrate top-level `items` under "ayush"
            legacy_items = self._clean_items(data.get("items"))
            out = {self.DEFAULT_USER: legacy_items} if legacy_items else {}
        self._cache_sig = sig
        self._cache_data = {u: list(items) for u, items in out.items()}
        return out

    def _read_locked(self, user=None):
        ukey = self._resolve_user(user)
        by_user = self._read_all_locked()
        return list(by_user.get(ukey, ()))

    def _write_all_locked(self, by_user):
        parent = os.path.dirname(self.path)
        if parent:
            os.makedirs(parent, exist_ok=True)
        payload = json.dumps({"users": by_user}, ensure_ascii=False, indent=2).encode("utf-8")
        fd, tmp_path = tempfile.mkstemp(prefix=".watchlist.", suffix=".tmp", dir=parent or None)
        try:
            with os.fdopen(fd, "wb") as f:
                f.write(payload)
                f.flush()
                os.fsync(f.fileno())
            os.replace(tmp_path, self.path)
        except Exception:
            try:
                os.unlink(tmp_path)
            except OSError:
                pass
            raise
        self._cache_sig = self._stat_sig()
        self._cache_data = {u: list(items) for u, items in by_user.items()}

    def list_items(self, user=None):
        with self._lock:
            items = self._read_locked(user=user)
        items.sort(key=lambda x: int(x.get("addedAt") or 0), reverse=True)
        return items

    def id_set(self, user=None):
        with self._lock:
            items = self._read_locked(user=user)
        return {_watchlist_key(x.get("mediaType"), x["id"]) for x in items}

    def contains(self, media_type, tmdb_id, user=None):
        mt = "tv" if str(media_type or "").strip().lower() == "tv" else "movie"
        tid = _safe_int(tmdb_id)
        if not tid or tid <= 0:
            return False
        return _watchlist_key(mt, tid) in self.id_set(user=user)

    def mutate(self, tmdb_id, media_type, action="toggle", meta=None, user=None):
        mt = "tv" if str(media_type).strip().lower() == "tv" else "movie"
        key = _watchlist_key(mt, tmdb_id)
        meta = meta if isinstance(meta, dict) else {}
        ukey = self._resolve_user(user)

        with self._lock:
            by_user = self._read_all_locked()
            items = list(by_user.get(ukey, ()))
            existing_idx = next(
                (i for i, x in enumerate(items) if _watchlist_key(x.get("mediaType"), x["id"]) == key),
                None,
            )
            in_list = existing_idx is not None

            if action == "remove" or (action == "toggle" and in_list):
                if existing_idx is not None:
                    items.pop(existing_idx)
                    by_user[ukey] = items
                    self._write_all_locked(by_user)
                new_state = False
            else:
                entry = {
                    "id": int(tmdb_id),
                    "mediaType": mt,
                    "title": _clip(meta.get("title") or "Untitled", 160),
                    "year": _safe_int(meta.get("year")),
                    "poster": meta.get("poster") or None,
                    "backdrop": meta.get("backdrop") or None,
                    "overview": _clip(meta.get("overview") or "", 240),
                    "voteAverage": _vote_avg(meta.get("voteAverage")),
                    "addedAt": int(time.time()),
                }
                if existing_idx is not None:
                    # Preserve original metadata if new call omitted optional fields
                    prev = items[existing_idx]
                    for field in ("title", "year", "poster", "backdrop", "overview", "voteAverage"):
                        if not entry.get(field) and prev.get(field):
                            entry[field] = prev[field]
                    items[existing_idx] = entry
                else:
                    items.insert(0, entry)
                by_user[ukey] = items
                self._write_all_locked(by_user)
                new_state = True

            ids = sorted({_watchlist_key(x.get("mediaType"), x["id"]) for x in items})
            return new_state, len(items), ids
