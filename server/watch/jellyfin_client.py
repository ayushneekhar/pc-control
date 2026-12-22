"""Jellyfin & Seerr HTTP helpers, cache invalidation, item waiters, segments, and TV metadata."""

import json
import os
import threading
import time
import urllib.error
import urllib.parse

import http_pool as _http_pool
import subsync as _subsync_mod

from .constants import (
    GENRES_CACHE_TTL_SEC,
    JELLYFIN_ITEM_ID_RE,
    LIBRARY_INDEX_TTL_SEC,
    PLAYER_CLIENT_NAME,
    PLAYER_CLIENT_VERSION,
    PLAYER_DEVICE_ID,
    SEGMENTS_CACHE_MAX_ITEMS,
    SEGMENTS_CACHE_TTL_SEC,
    SERVER_ID_CACHE_TTL_SEC,
    USER_ID_CACHE_TTL_SEC,
)
from .helpers import (
    _match_item_by_tmdb,
    _parse_provider_tmdb,
    _put_bounded_ttl_cache,
    _safe_int,
    normalize_jf_id,
    parse_chapters,
    parse_media_segments,
    parse_trickplay_info,
)

_select_media_source = _subsync_mod.select_media_source
_get_media_streams = _subsync_mod.get_media_streams


class JellyfinClientMixin:
    """Core Jellyfin/Seerr HTTP client, caching, library indexing, and item metadata."""

    def invalidate_caches(self, clear_library=False, clear_segments=False, user=None):
        with self._lock:
            if user is not None:
                ukey = str(user).strip().lower() or "ayush"
                self._home_caches.pop(ukey, None)
                self._home_generations[ukey] = self._home_generations.get(ukey, 0) + 1
                if clear_library:
                    self._library_index_caches.pop(ukey, None)
                    self._tv_meta_cache.clear()
            else:
                self._home_caches.clear()
                for key in self._home_generations:
                    self._home_generations[key] += 1
                if clear_library:
                    self._library_index_caches.clear()
                    self._tv_meta_cache.clear()
            if clear_segments:
                self._segments_cache.clear()
                self._tv_meta_cache.clear()

    def invalidate_tv_item_metadata(self, item_id=None):
        norm_id = normalize_jf_id(item_id) if item_id else None
        with self._lock:
            if not norm_id:
                self._tv_meta_cache.clear()
            else:
                to_drop = [k for k in self._tv_meta_cache if k[1] == norm_id]
                for k in to_drop:
                    self._tv_meta_cache.pop(k, None)

    def notify_item_updated(self, item_id=None):
        """Wake any callers waiting for Jellyfin to finish refreshing an item's streams."""
        norm_id = normalize_jf_id(item_id) if item_id else None
        self.invalidate_tv_item_metadata(norm_id)
        with self._lock:
            events = set()
            if norm_id:
                events.update(self._item_update_waiters.get(norm_id, ()))
                events.update(self._item_update_waiters.get("*", ()))
            else:
                for ev_set in self._item_update_waiters.values():
                    events.update(ev_set)
        for ev in events:
            ev.set()

    def _register_item_update_waiter(self, item_id):
        norm_id = normalize_jf_id(item_id) or "*"
        ev = threading.Event()
        with self._lock:
            self._item_update_waiters.setdefault(norm_id, set()).add(ev)
        return norm_id, ev

    def _unregister_item_update_waiter(self, norm_id, ev):
        with self._lock:
            bucket = self._item_update_waiters.get(norm_id)
            if bucket is not None:
                bucket.discard(ev)
                if not bucket:
                    self._item_update_waiters.pop(norm_id, None)

    def refresh_item_and_wait(self, item_id, uid=None, predicate=None, timeout=6.0, fields=None):
        """Trigger a Jellyfin item refresh and wait on item-update/library-changed events until predicate passes."""
        norm_id = normalize_jf_id(item_id)
        if not norm_id:
            return None
        eff_uid = str(uid or "").strip() or None
        if not eff_uid:
            try:
                eff_uid = self._jf_user_id(timeout=4)
            except Exception:
                eff_uid = None
        if not eff_uid:
            return None

        eff_fields = fields or "MediaSources,MediaStreams,Path,Overview,ProviderIds,ImageTags,ParentBackdropItemId,SeriesId"
        wait_key, waiter = self._register_item_update_waiter(norm_id)
        try:
            refresh_qs = urllib.parse.urlencode({
                "MetadataRefreshMode": "Default",
                "ImageRefreshMode": "Default",
                "ReplaceAllMetadata": "false",
                "ReplaceAllImages": "false",
            })
            refresh_ok = False
            try:
                self._jf_request(
                    "POST",
                    f"/Items/{norm_id}/Refresh?{refresh_qs}",
                    body=None,
                    timeout=8,
                    include_client_meta=True,
                )
                refresh_ok = True
            except Exception:
                refresh_ok = False

            deadline = time.monotonic() + max(0.2, float(timeout))
            latest_item = None
            while True:
                try:
                    fetched = self._jf_get(
                        f"/Users/{eff_uid}/Items/{norm_id}?{urllib.parse.urlencode({'Fields': eff_fields})}",
                        timeout=6,
                    )
                    if isinstance(fetched, dict) and fetched.get("Id"):
                        latest_item = fetched
                        if predicate is None or predicate(fetched):
                            break
                except Exception:
                    pass

                if not refresh_ok:
                    break
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    break
                # Wait for real Jellyfin webhook (ItemUpdated) or WebSocket (LibraryChanged) wakeups,
                # capped per slice so environments without the webhook plugin still converge cleanly.
                waiter.wait(timeout=min(1.25, remaining))
                waiter.clear()

            self.invalidate_tv_item_metadata(norm_id)
            return latest_item
        finally:
            self._unregister_item_update_waiter(wait_key, waiter)

    def get_media_segments(self, item_id, uid=None, use_cache=True):
        """Fetch Jellyfin /MediaSegments/{itemId} with 5-minute in-memory TTL caching and graceful fallback."""
        norm_id = normalize_jf_id(item_id)
        if not norm_id:
            return []
        base_key = self._jellyfin_url_fn().rstrip("/")
        cache_key = (base_key, norm_id)
        now = time.time()
        if use_cache:
            with self._lock:
                cached = self._segments_cache.get(cache_key)
                if cached is not None and (now - cached[0]) < SEGMENTS_CACHE_TTL_SEC:
                    return list(cached[1])

        eff_uid = str(uid or "").strip() or None
        if not eff_uid:
            try:
                eff_uid = self._jf_user_id(timeout=4)
            except Exception:
                eff_uid = None

        path = f"/MediaSegments/{norm_id}"
        if eff_uid:
            path = f"{path}?{urllib.parse.urlencode({'userId': eff_uid})}"

        try:
            raw = self._jf_get(path, timeout=5)
            segments = parse_media_segments(raw)
        except urllib.error.HTTPError as e:
            if e.code in (400, 404):
                segments = []
            else:
                return []
        except Exception:
            return []

        with self._lock:
            _put_bounded_ttl_cache(
                self._segments_cache,
                cache_key,
                segments,
                SEGMENTS_CACHE_TTL_SEC,
                SEGMENTS_CACHE_MAX_ITEMS,
            )
        return list(segments)

    def get_tv_item_metadata(self, item_id, series_id=None, uid=None, use_cache=True, media_source_id=None):
        """Fetch cached chapters, trickplay metadata, file name, authoritative subtitle tracks, and TMDB ID."""
        empty = {
            "chapters": [],
            "trickplay": None,
            "tmdbId": None,
            "fileName": None,
            "subtitleTracks": [],
        }
        norm_id = normalize_jf_id(item_id)
        if not norm_id:
            return empty
        norm_series = normalize_jf_id(series_id) if series_id else None
        norm_ms = str(media_source_id or "").strip()
        base_key = self._jellyfin_url_fn().rstrip("/")
        cache_key = (base_key, norm_id, norm_series or "", norm_ms)
        now = time.time()
        if use_cache:
            with self._lock:
                cached = self._tv_meta_cache.get(cache_key)
                if cached is not None and (now - cached[0]) < SEGMENTS_CACHE_TTL_SEC:
                    return dict(cached[1])

        eff_uid = str(uid or "").strip() or None
        if not eff_uid:
            try:
                eff_uid = self._jf_user_id(timeout=4)
            except Exception:
                eff_uid = None

        fields = "Chapters,Trickplay,ProviderIds,MediaSources,MediaStreams,Path,SeriesId"
        item = None
        if eff_uid:
            try:
                item = self._jf_get(
                    f"/Users/{eff_uid}/Items/{norm_id}?{urllib.parse.urlencode({'Fields': fields})}",
                    timeout=5,
                )
            except Exception:
                item = None
        if not isinstance(item, dict):
            try:
                res = self._jf_get(
                    f"/Items?{urllib.parse.urlencode({'Ids': norm_id, 'Fields': fields})}",
                    timeout=5,
                )
                items = res.get("Items") if isinstance(res, dict) else None
                if isinstance(items, list) and items and isinstance(items[0], dict):
                    item = items[0]
            except Exception:
                item = None

        if not isinstance(item, dict):
            return empty

        ms0 = _select_media_source(item, media_source_id=norm_ms or None)
        ms_id = str(ms0.get("Id") or "").strip() or None
        raw_path = str(ms0.get("Path") or item.get("Path") or "").strip()
        file_name = os.path.basename(raw_path) if raw_path else (str(ms0.get("Name") or "").strip() or None)

        raw_streams = _get_media_streams(item, media_source_id=norm_ms or None)
        subtitle_tracks = []
        for stream in (raw_streams or []):
            if not isinstance(stream, dict) or str(stream.get("Type") or "") != "Subtitle":
                continue
            s_idx = _safe_int(stream.get("Index"))
            if s_idx is None:
                continue
            title = str(
                stream.get("DisplayTitle")
                or stream.get("Title")
                or stream.get("Language")
                or f"Subtitle {s_idx}"
            ).strip()
            subtitle_tracks.append({
                "index": s_idx,
                "displayTitle": title,
                "language": (str(stream["Language"]) if stream.get("Language") else None),
                "codec": (str(stream["Codec"]) if stream.get("Codec") else None),
                "isExternal": bool(stream.get("IsExternal")),
                "isDefault": bool(stream.get("IsDefault")),
            })

        chapters = parse_chapters(item, norm_id)
        trickplay = parse_trickplay_info(item, norm_id, media_source_id=ms_id)

        item_type = str(item.get("Type") or "").strip().lower()
        eff_series_id = norm_series or normalize_jf_id(item.get("SeriesId"))
        tmdb_id = None
        if item_type == "episode" and eff_series_id:
            ukey = self._active_user_key()
            with self._lock:
                _lib_ts, lib_idx = self._library_index_caches.get(ukey, (0.0, None))
                if lib_idx and isinstance(lib_idx.get("series_tmdb"), dict):
                    tmdb_id = lib_idx["series_tmdb"].get(eff_series_id)
            if not tmdb_id and eff_uid:
                try:
                    series_item = self._jf_get(
                        f"/Users/{eff_uid}/Items/{eff_series_id}?{urllib.parse.urlencode({'Fields': 'ProviderIds'})}",
                        timeout=4,
                    )
                    if isinstance(series_item, dict):
                        tmdb_id = _parse_provider_tmdb(series_item.get("ProviderIds"))
                except Exception:
                    tmdb_id = None
        else:
            tmdb_id = _parse_provider_tmdb(item.get("ProviderIds"))

        meta = {
            "chapters": chapters,
            "trickplay": trickplay,
            "tmdbId": tmdb_id,
            "fileName": file_name,
            "subtitleTracks": subtitle_tracks,
        }
        with self._lock:
            _put_bounded_ttl_cache(
                self._tv_meta_cache,
                cache_key,
                meta,
                SEGMENTS_CACHE_TTL_SEC,
                SEGMENTS_CACHE_MAX_ITEMS,
            )
        return dict(meta)

    # ------------------------------------------------------------------ HTTP helpers

    def jellyfin_auth_headers(self, include_client_meta=False):
        key = self._jellyfin_key_fn()
        if include_client_meta:
            auth = (
                f'MediaBrowser Client="{PLAYER_CLIENT_NAME}", '
                f'Device="Android", '
                f'DeviceId="{PLAYER_DEVICE_ID}", '
                f'Version="{PLAYER_CLIENT_VERSION}", '
                f'Token="{key}"'
            )
        else:
            auth = f'MediaBrowser Token="{key}"'
        return {"Authorization": auth}

    def _jf_request(self, method, path, body=None, timeout=8, include_client_meta=False):
        base = self._jellyfin_url_fn().rstrip("/")
        headers = self.jellyfin_auth_headers(include_client_meta=include_client_meta)
        headers["Accept"] = "application/json"
        data = None
        if body is not None:
            data = json.dumps(body, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json"
        elif method in ("POST", "PUT"):
            data = b""
        return _http_pool.request_json(method, f"{base}{path}", headers=headers, body=data, timeout=timeout)

    def _jf_get(self, path, timeout=8):
        return self._jf_request("GET", path, timeout=timeout)

    def _jf_server_id(self, timeout=2):
        """Return cached Jellyfin public server ID for the active base URL."""
        base = self._jellyfin_url_fn().rstrip("/")
        now = time.monotonic()
        with self._lock:
            entry = self._server_id_cache.get(base)
            if entry is not None and (now - entry[0]) < SERVER_ID_CACHE_TTL_SEC:
                return entry[1]
        info = self._jf_get("/System/Info/Public", timeout=timeout)
        server_id = info.get("Id") if isinstance(info, dict) else None
        if server_id:
            with self._lock:
                self._server_id_cache[base] = (time.monotonic(), server_id)
        return server_id

    def _find_jf_item_by_tmdb(self, include_type, tmdb_id, timeout=6):
        """Query Jellyfin directly by TMDB provider ID with strict ProviderIds verification."""
        qs = urllib.parse.urlencode({
            "Recursive": "true",
            "IncludeItemTypes": include_type,
            "AnyProviderIdEquals": f"tmdb.{tmdb_id}",
            "Fields": "ProviderIds",
        })
        data = self._jf_get(f"/Items?{qs}", timeout=timeout)
        items = data.get("Items") if isinstance(data, dict) else []
        matched = _match_item_by_tmdb(items, tmdb_id)
        return normalize_jf_id(matched["Id"]) if matched else None

    def _jf_user_id(self, timeout=6):
        pref = self._active_user_key()
        now = time.time()
        with self._lock:
            entry = self._user_id_cache.get(pref)
            if entry is not None:
                ts, cached = entry
                if cached and (now - ts) < USER_ID_CACHE_TTL_SEC:
                    return cached
        users = self._jf_get("/Users", timeout=timeout)
        if not isinstance(users, list) or not users:
            raise ValueError("No Jellyfin users found")
        chosen = None
        chosen_name = None
        for u in users:
            if isinstance(u, dict) and str(u.get("Name") or "").strip().lower() == pref and u.get("Id"):
                chosen = str(u["Id"])
                chosen_name = str(u.get("Name") or "").strip() or pref
                break
        if not chosen:
            for u in users:
                if isinstance(u, dict) and u.get("Id"):
                    chosen = str(u["Id"])
                    chosen_name = str(u.get("Name") or "").strip() or pref
                    break
        if not chosen:
            raise ValueError("No valid Jellyfin user ID")
        with self._lock:
            self._user_id_cache[pref] = (time.time(), chosen)
            self._user_name_cache[pref] = chosen_name
        return chosen

    def _seerr_get(self, path, timeout=8):
        return self._seerr_client_fn()._req("GET", path, timeout=timeout)

    def _library_index(self, force_refresh=False):
        """Returns dict: by_tmdb {(mediaType, tmdbId): jfId}, series_tmdb {jfSeriesId: tmdbId}, has_logo set, total int."""
        ukey = self._active_user_key()
        now = time.time()
        wait_event = None
        my_event = None
        if not force_refresh:
            with self._lock:
                ts, cached = self._library_index_caches.get(ukey, (0.0, None))
                if cached is not None and (now - ts) < LIBRARY_INDEX_TTL_SEC:
                    return cached
                existing_ev = self._library_inflight_events.get(ukey)
                if existing_ev is not None:
                    wait_event = existing_ev
                else:
                    my_event = threading.Event()
                    self._library_inflight_events[ukey] = my_event

            if wait_event is not None:
                wait_event.wait(timeout=10.0)
                with self._lock:
                    ts, cached = self._library_index_caches.get(ukey, (0.0, None))
                    if cached is not None and (time.time() - ts) < LIBRARY_INDEX_TTL_SEC:
                        return cached
                with self._lock:
                    if ukey not in self._library_inflight_events:
                        my_event = threading.Event()
                        self._library_inflight_events[ukey] = my_event

        try:
            uid = self._jf_user_id(timeout=5)
            qs = urllib.parse.urlencode({
                "IncludeItemTypes": "Movie,Series",
                "Recursive": "true",
                "Fields": "ProviderIds,ImageTags",
                "Limit": "1000",
            })
            data = self._jf_get(f"/Users/{uid}/Items?{qs}", timeout=8)
            items = data.get("Items") if isinstance(data, dict) else []
            by_tmdb = {}
            series_tmdb = {}
            has_logo = set()
            for it in items if isinstance(items, list) else []:
                if not isinstance(it, dict):
                    continue
                jf_id = str(it.get("Id") or "").strip()
                if not JELLYFIN_ITEM_ID_RE.match(jf_id):
                    continue
                itype = str(it.get("Type") or "")
                mtype = "tv" if itype == "Series" else "movie" if itype == "Movie" else None
                if not mtype:
                    continue
                img_tags = it.get("ImageTags")
                if isinstance(img_tags, dict) and img_tags.get("Logo"):
                    has_logo.add(jf_id)
                tid = _parse_provider_tmdb(it.get("ProviderIds"))
                if tid:
                    by_tmdb[(mtype, tid)] = jf_id
                    if mtype == "tv":
                        series_tmdb[jf_id] = tid

            index = {
                "by_tmdb": by_tmdb,
                "series_tmdb": series_tmdb,
                "has_logo": has_logo,
                "total": int(data.get("TotalRecordCount") or len(items or [])),
            }
            with self._lock:
                self._library_index_caches[ukey] = (time.time(), index)
            return index
        finally:
            if my_event is not None:
                with self._lock:
                    if self._library_inflight_events.get(ukey) is my_event:
                        self._library_inflight_events.pop(ukey, None)
                    my_event.set()

    def _get_genres(self, media_type):
        mt = "tv" if media_type == "tv" else "movie"
        now = time.time()
        with self._lock:
            cached = self._genres_cache.get(mt)
            if cached and (now - cached[0]) < GENRES_CACHE_TTL_SEC:
                return cached[1]
        try:
            raw = self._seerr_get(f"/genres/{mt}", timeout=6)
            out = []
            for g in raw if isinstance(raw, list) else []:
                if isinstance(g, dict) and _safe_int(g.get("id")) and g.get("name"):
                    out.append({"id": int(g["id"]), "name": str(g["name"]).strip()})
            if out:
                with self._lock:
                    self._genres_cache[mt] = (time.time(), out)
            return out
        except Exception:
            return []
