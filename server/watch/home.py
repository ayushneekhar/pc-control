"""Watch home feed aggregation, item normalizers, discovery rails/SWR, and hero curation."""

import threading
import time
import urllib.parse

import http_pool as _http_pool

from .constants import (
    HOME_CACHE_TTL_SEC,
    HOME_RAIL_SPECS,
    JELLYFIN_ITEM_ID_RE,
    MAX_HERO_ITEMS,
    RAILS_CACHE_STALE_SEC,
    RAILS_CACHE_TTL_SEC,
    TICKS_PER_SEC,
)
from .helpers import (
    _SUBTASK_EXECUTOR,
    _clip,
    _format_episode_label,
    _jf_img_url,
    _logo_url_from_item,
    _parse_provider_tmdb,
    _safe_float,
    _safe_int,
    _seerr_media_status,
    _submit_ctx,
    _tmdb_img,
    _vote_avg,
    _watchlist_key,
    _year,
)


class HomeMixin:
    """Home aggregation, discovery rails/SWR, continue watching, and hero picking."""

    # ------------------------------------------------------------------ Normalizers

    def _normalize_seerr_item(self, x, forced_type=None, lib_index=None, watchlist_ids=None, hero_quality=False):
        if not isinstance(x, dict):
            return None
        mtype = forced_type or x.get("mediaType")
        if mtype not in ("movie", "tv"):
            return None
        tid = _safe_int(x.get("id"))
        if not tid or tid <= 0:
            return None
        title = x.get("title") or x.get("name") or x.get("originalTitle") or x.get("originalName") or "Untitled"
        status = _seerr_media_status(x.get("mediaInfo"))
        jf_id = None
        logo_url = None
        if lib_index:
            jf_id = lib_index.get("by_tmdb", {}).get((mtype, tid))
            if jf_id and status in ("none", "deleted", "requested", "partial"):
                status = "available"
            if jf_id and jf_id in (lib_index.get("has_logo") or ()):
                logo_url = _jf_img_url(jf_id, "Logo", max_width=600)

        key = _watchlist_key(mtype, tid)
        return {
            "id": tid,
            "mediaType": mtype,
            "title": _clip(title, 160),
            "year": _year(x.get("releaseDate") or x.get("firstAirDate")),
            "overview": _clip(x.get("overview") or "", 280),
            "poster": _tmdb_img(x.get("posterPath"), size="w500" if hero_quality else "w300"),
            "backdrop": _tmdb_img(x.get("backdropPath"), size="w1280" if hero_quality else "w780"),
            "logoUrl": logo_url,
            "voteAverage": _vote_avg(x.get("voteAverage")),
            "status": status,
            "jellyfinItemId": jf_id,
            "inWatchlist": key in watchlist_ids if watchlist_ids is not None else False,
            "genres": [],
        }

    def _normalize_jf_library_item(self, it, watchlist_ids=None, hero_quality=False):
        if not isinstance(it, dict):
            return None
        jf_id = str(it.get("Id") or "").strip()
        if not JELLYFIN_ITEM_ID_RE.match(jf_id):
            return None
        itype = str(it.get("Type") or "")
        if itype == "Series":
            mtype = "tv"
        elif itype == "Movie":
            mtype = "movie"
        else:
            return None

        tid = _parse_provider_tmdb(it.get("ProviderIds")) or 0
        has_backdrop = bool(it.get("BackdropImageTags"))
        backdrop_w = 1280 if hero_quality else 780
        poster_w = 500 if hero_quality else 400
        poster_url = _jf_img_url(jf_id, "Primary", max_width=poster_w)
        backdrop_url = _jf_img_url(jf_id, "Backdrop", max_width=backdrop_w) if has_backdrop else None
        logo_url = _logo_url_from_item(it, jf_id)
        genres = [str(g) for g in (it.get("Genres") or []) if isinstance(g, str) and g.strip()][:5]

        key = _watchlist_key(mtype, tid) if tid > 0 else ""
        ud = it.get("UserData") if isinstance(it.get("UserData"), dict) else {}
        played = bool(ud.get("Played"))
        pos_ticks = 0 if played else max(0, _safe_int(ud.get("PlaybackPositionTicks")) or 0)
        run_ticks = max(0, _safe_int(it.get("RunTimeTicks")) or 0)
        return {
            "id": tid,
            "mediaType": mtype,
            "title": _clip(it.get("Name") or "Untitled", 160),
            "year": _safe_int(it.get("ProductionYear")),
            "overview": _clip(it.get("Overview") or "", 280),
            "poster": poster_url,
            "backdrop": backdrop_url,
            "logoUrl": logo_url,
            "voteAverage": _vote_avg(it.get("CommunityRating")),
            "status": "available",
            "jellyfinItemId": jf_id,
            "played": played,
            "inWatchlist": bool(key and watchlist_ids is not None and key in watchlist_ids),
            "genres": genres,
            "positionTicks": pos_ticks,
            "runtimeTicks": run_ticks,
        }

    def _normalize_continue_item(self, it, series_tmdb, is_next_up=False):
        if not isinstance(it, dict):
            return None
        jf_id = str(it.get("Id") or "").strip()
        if not JELLYFIN_ITEM_ID_RE.match(jf_id):
            return None
        itype = str(it.get("Type") or "")
        ud = it.get("UserData") if isinstance(it.get("UserData"), dict) else {}
        pos_ticks = max(0, _safe_int(ud.get("PlaybackPositionTicks")) or 0)
        run_ticks = max(0, _safe_int(it.get("RunTimeTicks")) or 0)
        played_pct = _safe_float(ud.get("PlayedPercentage"))
        if played_pct is None:
            played_pct = (pos_ticks / run_ticks * 100.0) if (run_ticks > 0 and pos_ticks > 0) else 0.0
        progress_pct = round(max(0.0, min(100.0, played_pct)), 1)

        rem_min = None
        if run_ticks > 0 and run_ticks > pos_ticks:
            rem_min = max(1, int(round((run_ticks - pos_ticks) / TICKS_PER_SEC / 60.0)))

        if itype == "Episode":
            series_id_raw = str(it.get("SeriesId") or "").strip()
            series_id = series_id_raw if JELLYFIN_ITEM_ID_RE.match(series_id_raw) else None
            parent_backdrop_raw = str(it.get("ParentBackdropItemId") or "").strip()
            parent_backdrop_id = parent_backdrop_raw if JELLYFIN_ITEM_ID_RE.match(parent_backdrop_raw) else None
            tmdb_id = series_tmdb.get(series_id) if series_id else None
            sn = _safe_int(it.get("ParentIndexNumber"))
            en = _safe_int(it.get("IndexNumber"))
            ep_label = _format_episode_label(sn, en)

            # Episode Primary in Jellyfin is a 16:9 still; fall back to Series Backdrop
            img_tags = it.get("ImageTags") if isinstance(it.get("ImageTags"), dict) else {}
            if img_tags.get("Primary"):
                backdrop_url = _jf_img_url(jf_id, "Primary", series_id=series_id, max_width=720)
            else:
                bd_target = parent_backdrop_id or series_id or jf_id
                backdrop_url = _jf_img_url(bd_target, "Backdrop", series_id=series_id, max_width=720)
            poster_url = _jf_img_url(series_id or jf_id, "Primary", max_width=400)

            return {
                "id": int(tmdb_id or 0),
                "mediaType": "tv",
                "title": _clip(it.get("SeriesName") or it.get("Name") or "Untitled", 160),
                "year": _safe_int(it.get("ProductionYear")),
                "status": "available",
                "jellyfinItemId": jf_id,
                "seriesId": series_id,
                "episodeLabel": ep_label,
                "episodeTitle": _clip(it.get("Name") or "", 140) or None,
                "seasonNumber": sn,
                "episodeNumber": en,
                "progressPct": progress_pct,
                "positionTicks": pos_ticks,
                "runtimeTicks": run_ticks,
                "remainingMinutes": rem_min,
                "isNextUp": bool(is_next_up),
                "backdrop": backdrop_url,
                "poster": poster_url,
            }

        if itype == "Movie":
            tmdb_id = _parse_provider_tmdb(it.get("ProviderIds")) or 0
            has_bd = bool(it.get("BackdropImageTags"))
            backdrop_url = _jf_img_url(jf_id, "Backdrop" if has_bd else "Primary", max_width=720)
            poster_url = _jf_img_url(jf_id, "Primary", max_width=400)
            return {
                "id": int(tmdb_id),
                "mediaType": "movie",
                "title": _clip(it.get("Name") or "Untitled", 160),
                "year": _safe_int(it.get("ProductionYear")),
                "status": "available",
                "jellyfinItemId": jf_id,
                "seriesId": None,
                "episodeLabel": None,
                "episodeTitle": None,
                "seasonNumber": None,
                "episodeNumber": None,
                "progressPct": progress_pct,
                "positionTicks": pos_ticks,
                "runtimeTicks": run_ticks,
                "remainingMinutes": rem_min,
                "isNextUp": False,
                "backdrop": backdrop_url,
                "poster": poster_url,
            }
        return None

    # ------------------------------------------------------------------ Sub-fetchers

    def _fetch_continue_watching(self, uid, series_tmdb):
        fields = "ProviderIds,Overview,CommunityRating,ProductionYear,RunTimeTicks,UserData,ImageTags"

        def _get_resume():
            qs = urllib.parse.urlencode({"Limit": "15", "Fields": fields, "MediaTypes": "Video"})
            d = self._jf_get(f"/Users/{uid}/Items/Resume?{qs}", timeout=6)
            return d.get("Items") if isinstance(d, dict) else []

        def _get_nextup():
            qs = urllib.parse.urlencode({"UserId": uid, "Limit": "15", "Fields": fields})
            d = self._jf_get(f"/Shows/NextUp?{qs}", timeout=6)
            return d.get("Items") if isinstance(d, dict) else []

        f_res = _submit_ctx(_SUBTASK_EXECUTOR, _get_resume)
        f_nxt = _submit_ctx(_SUBTASK_EXECUTOR, _get_nextup)
        try:
            resume_items = f_res.result() or []
        except Exception:
            resume_items = []
        try:
            nextup_items = f_nxt.result() or []
        except Exception:
            nextup_items = []

        out = []
        seen_items = set()
        seen_series = set()

        for raw in resume_items:
            norm = self._normalize_continue_item(raw, series_tmdb, is_next_up=False)
            if not norm:
                continue
            seen_items.add(norm["jellyfinItemId"])
            if norm.get("seriesId"):
                seen_series.add(norm["seriesId"])
            out.append(norm)

        for raw in nextup_items:
            norm = self._normalize_continue_item(raw, series_tmdb, is_next_up=True)
            if not norm:
                continue
            if norm["jellyfinItemId"] in seen_items:
                continue
            if norm.get("seriesId") and norm["seriesId"] in seen_series:
                continue
            seen_items.add(norm["jellyfinItemId"])
            if norm.get("seriesId"):
                seen_series.add(norm["seriesId"])
            out.append(norm)

        return out[:20]

    def _fetch_recently_added(self, uid, watchlist_ids):
        qs = urllib.parse.urlencode({
            "Limit": "18",
            "Fields": "ProviderIds,Overview,Genres,CommunityRating,ProductionYear,RunTimeTicks,UserData,ImageTags",
            "IncludeItemTypes": "Movie,Series",
        })
        data = self._jf_get(f"/Users/{uid}/Items/Latest?{qs}", timeout=6)
        raw_items = data if isinstance(data, list) else (data.get("Items") if isinstance(data, dict) else [])
        out = []
        for raw in raw_items or []:
            norm = self._normalize_jf_library_item(raw, watchlist_ids=watchlist_ids)
            if norm:
                out.append(norm)
        return out

    def _fetch_rail_raw(self, spec):
        data = self._seerr_get(spec["path"], timeout=7)
        results = data.get("results") if isinstance(data, dict) else []
        items = []
        for raw in results if isinstance(results, list) else []:
            norm = self._normalize_seerr_item(
                raw,
                forced_type=spec.get("forcedType"),
                lib_index=None,
                watchlist_ids=None,
            )
            if norm:
                items.append(norm)
        if not items:
            return None
        rail = {
            "id": spec["id"],
            "title": spec["title"],
            "category": spec["category"],
            "items": items[:18],
        }
        if spec.get("mediaType"):
            rail["mediaType"] = spec["mediaType"]
        if spec.get("genreId") is not None:
            rail["genreId"] = spec["genreId"]
        if spec.get("networkId") is not None:
            rail["networkId"] = spec["networkId"]
        return rail

    def _enrich_rails(self, raw_rails, lib_index, watchlist_ids):
        by_tmdb = lib_index.get("by_tmdb") if isinstance(lib_index, dict) else {}
        has_logo = lib_index.get("has_logo") if isinstance(lib_index, dict) else ()
        enriched_rails = []
        for rail in raw_rails or []:
            enriched_items = []
            for it in rail.get("items") or []:
                item = dict(it)
                mtype = item.get("mediaType")
                tid = item.get("id")
                jf_id = by_tmdb.get((mtype, tid)) if (by_tmdb and mtype and tid) else None
                status = item.get("status") or "none"
                if jf_id and status in ("none", "deleted", "requested", "partial"):
                    status = "available"
                item["status"] = status
                item["jellyfinItemId"] = jf_id
                item["logoUrl"] = _jf_img_url(jf_id, "Logo", max_width=600) if (jf_id and jf_id in has_logo) else None
                key = _watchlist_key(mtype, tid) if (mtype and tid) else ""
                item["inWatchlist"] = bool(key and watchlist_ids is not None and key in watchlist_ids)
                enriched_items.append(item)
            out_rail = dict(rail)
            out_rail["items"] = enriched_items
            enriched_rails.append(out_rail)
        return enriched_rails

    def _fetch_all_raw_rails(self, pool=None):
        degraded = []
        rails_by_idx = {}
        eff_pool = pool or _http_pool.SHARED_EXECUTOR
        rail_futures = {
            idx: _submit_ctx(eff_pool, self._fetch_rail_raw, spec)
            for idx, spec in enumerate(HOME_RAIL_SPECS)
        }
        for idx, fut in rail_futures.items():
            try:
                rail = fut.result()
                if rail:
                    rails_by_idx[idx] = rail
            except Exception:
                degraded.append(HOME_RAIL_SPECS[idx]["id"])
        raw_rails = [rails_by_idx[i] for i in sorted(rails_by_idx.keys())]
        return raw_rails, degraded

    def _trigger_rails_swr(self):
        with self._lock:
            if self._rails_swr_running or self._rails_inflight_event is not None:
                return
            self._rails_swr_running = True

        def _bg():
            try:
                raw_rails, _ = self._fetch_all_raw_rails()
                if raw_rails:
                    with self._lock:
                        self._rails_cache = (time.time(), raw_rails)
            except Exception:
                pass
            finally:
                with self._lock:
                    self._rails_swr_running = False

        threading.Thread(target=_bg, daemon=True, name="watch-rails-swr").start()

    def _upgrade_hero_item(self, item, cw_by_tmdb, cw_by_jf):
        hero = dict(item)
        bd = hero.get("backdrop")
        if hero.get("jellyfinItemId") and isinstance(bd, str) and bd.startswith("/pc/api/jellyfin/image/"):
            hero["backdrop"] = _jf_img_url(hero["jellyfinItemId"], "Backdrop", max_width=1280)
        elif isinstance(bd, str) and "/w780/" in bd:
            hero["backdrop"] = _tmdb_img(bd.replace("/w780/", "/original/"), size="w1280")

        # Enrich with live Continue Watching resume ticks if available
        mtype = hero.get("mediaType")
        tid = _safe_int(hero.get("id")) or 0
        jf_id = hero.get("jellyfinItemId")
        cw = None
        if tid > 0 and (mtype, tid) in cw_by_tmdb:
            cw = cw_by_tmdb[(mtype, tid)]
        elif jf_id and jf_id in cw_by_jf:
            cw = cw_by_jf[jf_id]

        if cw is not None:
            cw_pos = max(0, _safe_int(cw.get("positionTicks")) or 0)
            cw_run = max(0, _safe_int(cw.get("runtimeTicks")) or 0)
            if cw_pos > 0:
                hero["positionTicks"] = cw_pos
                if cw_run > 0:
                    hero["runtimeTicks"] = cw_run
                if cw.get("episodeLabel"):
                    hero["resumeEpisodeLabel"] = cw["episodeLabel"]
                if cw.get("jellyfinItemId"):
                    hero["resumeJellyfinItemId"] = cw["jellyfinItemId"]
        return hero

    def _pick_hero_items(self, recently_added, rails, continue_watching, watchlist_ids, limit=MAX_HERO_ITEMS):
        cw_by_tmdb = {}
        cw_by_jf = {}
        for cw in continue_watching or []:
            if not isinstance(cw, dict):
                continue
            pos = max(0, _safe_int(cw.get("positionTicks")) or 0)
            if pos <= 0:
                continue
            tid = _safe_int(cw.get("id")) or 0
            mt = cw.get("mediaType")
            if tid > 0 and mt in ("movie", "tv") and (mt, tid) not in cw_by_tmdb:
                cw_by_tmdb[(mt, tid)] = cw
            for key_id in (cw.get("seriesId"), cw.get("jellyfinItemId")):
                if key_id and key_id not in cw_by_jf:
                    cw_by_jf[key_id] = cw

        picked = []
        seen = set()

        def _dedupe_key(it):
            mt = it.get("mediaType") or "movie"
            tid = _safe_int(it.get("id")) or 0
            if tid > 0:
                return (mt, tid)
            jf_id = it.get("jellyfinItemId")
            if jf_id:
                return ("jf", jf_id)
            return ("title", mt, str(it.get("title") or "").strip().lower())

        def _try_add(it):
            if len(picked) >= limit or not isinstance(it, dict):
                return False
            k = _dedupe_key(it)
            if k in seen:
                return False
            seen.add(k)
            picked.append(self._upgrade_hero_item(it, cw_by_tmdb, cw_by_jf))
            return True

        trending = next((r["items"] for r in rails if r.get("id") == "trending"), [])

        # 1. Up to 3 best available Jellyfin library highlights with crisp backdrops & overview
        lib_added = 0
        for item in recently_added:
            if lib_added >= 3 or len(picked) >= limit:
                break
            if item.get("id", 0) > 0 and item.get("backdrop") and item.get("overview"):
                if _try_add(item):
                    lib_added += 1

        # 2. Trending items that are already available in Jellyfin with a backdrop
        for item in trending:
            if len(picked) >= limit:
                break
            if item.get("status") == "available" and item.get("backdrop"):
                _try_add(item)

        # 3. Top trending items with a backdrop & overview
        for item in trending:
            if len(picked) >= limit:
                break
            if item.get("backdrop") and item.get("overview"):
                _try_add(item)

        # 4. Any trending item with a backdrop
        for item in trending:
            if len(picked) >= limit:
                break
            if item.get("backdrop"):
                _try_add(item)

        # 5. Remaining recently added items with a backdrop
        for item in recently_added:
            if len(picked) >= limit:
                break
            if item.get("backdrop"):
                _try_add(item)

        # 6. Other rail items with a backdrop
        for r in rails:
            if len(picked) >= limit:
                break
            if r.get("id") == "trending":
                continue
            for item in r.get("items") or []:
                if len(picked) >= limit:
                    break
                if item.get("backdrop"):
                    _try_add(item)

        # 7. Fallbacks without strict backdrop requirement
        if not picked:
            for item in recently_added:
                if _try_add(item) and len(picked) >= limit:
                    break
        if not picked:
            for r in rails:
                for item in r.get("items") or []:
                    if _try_add(item) and len(picked) >= limit:
                        break
                if len(picked) >= limit:
                    break
        if not picked and continue_watching:
            for cw in continue_watching:
                if len(picked) >= limit:
                    break
                key = _watchlist_key(cw["mediaType"], cw["id"]) if cw.get("id", 0) > 0 else ""
                _try_add({
                    "id": cw["id"],
                    "mediaType": cw["mediaType"],
                    "title": cw["title"],
                    "year": cw.get("year"),
                    "overview": cw.get("episodeTitle") or "",
                    "poster": cw.get("poster"),
                    "backdrop": cw.get("backdrop"),
                    "voteAverage": None,
                    "status": "available",
                    "jellyfinItemId": cw.get("jellyfinItemId"),
                    "inWatchlist": key in watchlist_ids,
                    "genres": [],
                    "positionTicks": max(0, _safe_int(cw.get("positionTicks")) or 0),
                    "runtimeTicks": max(0, _safe_int(cw.get("runtimeTicks")) or 0),
                    "resumeEpisodeLabel": cw.get("episodeLabel"),
                    "resumeJellyfinItemId": cw.get("jellyfinItemId"),
                })

        return picked[:limit]

    def home(self, force_refresh=False):
        """GET /pc/api/watch/home"""
        user_key = self._active_user_key()
        now = time.time()
        wait_event = None
        my_event = None
        if not force_refresh:
            with self._lock:
                ts, cached = self._home_caches.get(user_key, (0.0, None))
                if cached is not None and (now - ts) < HOME_CACHE_TTL_SEC:
                    return 200, cached
                existing_ev = self._home_inflight_events.get(user_key)
                if existing_ev is not None:
                    wait_event = existing_ev
                else:
                    my_event = threading.Event()
                    self._home_inflight_events[user_key] = my_event

            if wait_event is not None:
                wait_event.wait(timeout=12.0)
                with self._lock:
                    ts, cached = self._home_caches.get(user_key, (0.0, None))
                    if cached is not None and (time.time() - ts) < HOME_CACHE_TTL_SEC:
                        return 200, cached
                # Leader failed or timed out; fall through and compute ourselves
                with self._lock:
                    if user_key not in self._home_inflight_events:
                        my_event = threading.Event()
                        self._home_inflight_events[user_key] = my_event

        try:
            with self._lock:
                generation = self._home_generations.setdefault(user_key, 0)
            watchlist_ids = self.watchlist.id_set(user=user_key)
            degraded = []

            # Step 1: fetch Jellyfin user + library index (fast, ~15-30ms) so rails & continueWatching can enrich accurately
            uid = None
            lib_index = {"by_tmdb": {}, "series_tmdb": {}, "total": 0}
            try:
                uid = self._jf_user_id(timeout=5)
                lib_index = self._library_index(force_refresh=force_refresh)
            except Exception:
                degraded.append("jellyfin")

            # Check split discovery rails cache (25m fresh TTL + SWR background refresh; bypassed on force_refresh)
            raw_rails = None
            rails_wait_event = None
            my_rails_event = None
            need_sync_rails = True
            trigger_swr = False
            if not force_refresh:
                now_r = time.time()
                with self._lock:
                    r_ts, r_cached = self._rails_cache
                    if r_cached is not None:
                        age = now_r - r_ts
                        if age < RAILS_CACHE_TTL_SEC:
                            raw_rails = r_cached
                            need_sync_rails = False
                        elif age < RAILS_CACHE_STALE_SEC:
                            raw_rails = r_cached
                            need_sync_rails = False
                            trigger_swr = True
                    if need_sync_rails:
                        if self._rails_inflight_event is not None:
                            rails_wait_event = self._rails_inflight_event
                        else:
                            my_rails_event = threading.Event()
                            self._rails_inflight_event = my_rails_event
                if trigger_swr:
                    self._trigger_rails_swr()

            # Step 2: concurrently fetch Continue Watching, Recently Added, Active Downloads, and (if needed) Seerr Rails
            continue_watching = []
            recently_added = []
            downloads = []
            rails_by_idx = {}

            pool = _http_pool.SHARED_EXECUTOR
            f_cw = _submit_ctx(pool, self._fetch_continue_watching, uid, lib_index["series_tmdb"]) if uid else None
            f_latest = _submit_ctx(pool, self._fetch_recently_added, uid, watchlist_ids) if uid else None
            f_dl = _submit_ctx(pool, self._fetch_active_downloads)
            rail_futures = None
            if need_sync_rails and rails_wait_event is None:
                rail_futures = {
                    idx: _submit_ctx(pool, self._fetch_rail_raw, spec)
                    for idx, spec in enumerate(HOME_RAIL_SPECS)
                }

            if f_cw is not None:
                try:
                    continue_watching = f_cw.result()
                except Exception:
                    degraded.append("continue_watching")

            if f_latest is not None:
                try:
                    recently_added = f_latest.result()
                except Exception:
                    degraded.append("recently_added")

            try:
                downloads = f_dl.result()
            except Exception:
                degraded.append("downloads")

            if rail_futures is not None:
                try:
                    for idx, fut in rail_futures.items():
                        try:
                            rail = fut.result()
                            if rail:
                                rails_by_idx[idx] = rail
                        except Exception:
                            degraded.append(HOME_RAIL_SPECS[idx]["id"])
                    raw_rails = [rails_by_idx[i] for i in sorted(rails_by_idx.keys())]
                    if raw_rails:
                        with self._lock:
                            self._rails_cache = (time.time(), raw_rails)
                finally:
                    if my_rails_event is not None:
                        with self._lock:
                            if self._rails_inflight_event is my_rails_event:
                                self._rails_inflight_event = None
                            my_rails_event.set()
            elif rails_wait_event is not None:
                rails_wait_event.wait(timeout=10.0)
                with self._lock:
                    raw_rails = self._rails_cache[1] or []

            rails = self._enrich_rails(raw_rails or [], lib_index, watchlist_ids)
            hero_items = self._pick_hero_items(recently_added, rails, continue_watching, watchlist_ids)
            hero = hero_items[0] if hero_items else None

            payload = {
                "hero": hero,
                "heroItems": hero_items,
                "continueWatching": continue_watching,
                "recentlyAdded": recently_added,
                "downloads": downloads,
                "rails": rails,
                "watchlistIds": sorted(watchlist_ids),
                "libraryCount": lib_index.get("total", 0),
                "ts": int(time.time()),
                "degraded": degraded,
            }
            with self._lock:
                # A stop may have invalidated this user's resume data during the upstream calls.
                if self._home_generations[user_key] == generation:
                    self._home_caches[user_key] = (time.time(), payload)
            return 200, payload
        finally:
            if my_event is not None:
                with self._lock:
                    if self._home_inflight_events.get(user_key) is my_event:
                        self._home_inflight_events.pop(user_key, None)
                    my_event.set()
