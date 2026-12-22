"""Watch browse/discover, library & collections, watchlist endpoints, episodes, watched & surprise."""

import random
import urllib.error
import urllib.parse

from .constants import JELLYFIN_ITEM_ID_RE, TICKS_PER_SEC
from .helpers import (
    _SUBTASK_EXECUTOR,
    _clip,
    _format_episode_label,
    _jf_img_url,
    _logo_url_from_item,
    _safe_float,
    _safe_int,
    _submit_ctx,
    _tmdb_img,
    _vote_avg,
    extract_media_badges,
    normalize_jf_id,
    summarize_media_sources,
)


class BrowseMixin:
    """Detail resume enrichment, Seerr/library discover, watchlist API, episodes, and collections."""

    def get_resume_state(self, media_type, tmdb_id):
        """Best-effort live Jellyfin enrichment for detail screens (resume, ClearLogo, mediaBadges, watched state)."""
        mt = "tv" if str(media_type or "").strip().lower() == "tv" else "movie"
        tid = _safe_int(tmdb_id)
        if not tid or tid <= 0:
            return None
        try:
            uid = self._jf_user_id(timeout=3)
            lib_index = self._library_index()
            jf_id = lib_index.get("by_tmdb", {}).get((mt, tid))
            if not jf_id:
                return None

            if mt == "movie":
                it = self._jf_get(
                    f"/Users/{uid}/Items/{jf_id}?Fields=UserData,RunTimeTicks,ImageTags,MediaSources,MediaStreams",
                    timeout=4,
                )
                if not isinstance(it, dict):
                    return None
                ud = it.get("UserData") if isinstance(it.get("UserData"), dict) else {}
                played = bool(ud.get("Played"))
                pos_ticks = 0 if played else max(0, _safe_int(ud.get("PlaybackPositionTicks")) or 0)
                run_ticks = max(0, _safe_int(it.get("RunTimeTicks")) or 0)
                ms_list = it.get("MediaSources") if isinstance(it.get("MediaSources"), list) else []
                ms = ms_list[0] if ms_list and isinstance(ms_list[0], dict) else None
                res_dict = {
                    "jellyfinItemId": jf_id,
                    "played": played,
                    "logoUrl": _logo_url_from_item(it, jf_id),
                    "mediaBadges": extract_media_badges(ms, include_size=True),
                    "resumePositionTicks": pos_ticks,
                    "resumeRuntimeTicks": run_ticks,
                    "resumeJellyfinItemId": jf_id,
                    "resumeEpisodeLabel": None,
                    "resumeSeasonNumber": None,
                    "resumeEpisodeNumber": None,
                }
                summarized_ms = summarize_media_sources(ms_list)
                if len(summarized_ms) > 1:
                    res_dict["mediaSources"] = summarized_ms
                return res_dict

            # TV show: fetch series metadata (ClearLogo + watched) alongside Resume/NextUp episode
            def _fetch_series_meta():
                try:
                    return self._jf_get(f"/Users/{uid}/Items/{jf_id}?Fields=UserData,ImageTags", timeout=4)
                except Exception:
                    return None

            def _fetch_tv_episode():
                qs_res = urllib.parse.urlencode({
                    "ParentId": jf_id,
                    "IncludeItemTypes": "Episode",
                    "Recursive": "true",
                    "Limit": "1",
                    "Fields": "UserData,RunTimeTicks,MediaSources,MediaStreams",
                })
                rdata = self._jf_get(f"/Users/{uid}/Items/Resume?{qs_res}", timeout=4)
                ritems = rdata.get("Items") if isinstance(rdata, dict) else []
                ep = ritems[0] if isinstance(ritems, list) and ritems and isinstance(ritems[0], dict) else None
                if ep is None:
                    qs_nu = urllib.parse.urlencode({
                        "UserId": uid,
                        "SeriesId": jf_id,
                        "Limit": "1",
                        "Fields": "UserData,RunTimeTicks,MediaSources,MediaStreams",
                    })
                    ndata = self._jf_get(f"/Shows/NextUp?{qs_nu}", timeout=4)
                    nitems = ndata.get("Items") if isinstance(ndata, dict) else []
                    ep = nitems[0] if isinstance(nitems, list) and nitems and isinstance(nitems[0], dict) else None
                if ep is None:
                    qs_first = urllib.parse.urlencode({
                        "UserId": uid,
                        "Limit": "1",
                        "Fields": "UserData,RunTimeTicks,MediaSources,MediaStreams",
                    })
                    fdata = self._jf_get(f"/Shows/{jf_id}/Episodes?{qs_first}", timeout=4)
                    fitems = fdata.get("Items") if isinstance(fdata, dict) else []
                    ep = fitems[0] if isinstance(fitems, list) and fitems and isinstance(fitems[0], dict) else None
                    if ep is not None:
                        return ep, False
                return ep, True

            f_series = _submit_ctx(_SUBTASK_EXECUTOR, _fetch_series_meta)
            f_ep = _submit_ctx(_SUBTASK_EXECUTOR, _fetch_tv_episode)
            series_meta = f_series.result()
            try:
                ep, is_resume_or_nextup = f_ep.result()
            except Exception:
                ep, is_resume_or_nextup = None, False

            series_ud = series_meta.get("UserData") if isinstance(series_meta, dict) and isinstance(series_meta.get("UserData"), dict) else {}
            logo_url = _logo_url_from_item(series_meta, jf_id) if isinstance(series_meta, dict) else (
                _jf_img_url(jf_id, "Logo", max_width=600) if jf_id in (lib_index.get("has_logo") or ()) else None
            )
            ms_list = ep.get("MediaSources") if isinstance(ep, dict) and isinstance(ep.get("MediaSources"), list) else []
            ms = ms_list[0] if ms_list and isinstance(ms_list[0], dict) else None
            media_badges = extract_media_badges(ms, include_size=False)

            out = {
                "jellyfinItemId": jf_id,
                "played": bool(series_ud.get("Played")),
                "logoUrl": logo_url,
                "mediaBadges": media_badges,
                "resumePositionTicks": 0,
                "resumeRuntimeTicks": 0,
                "resumeJellyfinItemId": None,
                "resumeEpisodeLabel": None,
                "resumeSeasonNumber": None,
                "resumeEpisodeNumber": None,
            }
            if ep is not None and is_resume_or_nextup:
                ep_id = normalize_jf_id(ep.get("Id"))
                ud = ep.get("UserData") if isinstance(ep.get("UserData"), dict) else {}
                played = bool(ud.get("Played"))
                pos_ticks = 0 if played else max(0, _safe_int(ud.get("PlaybackPositionTicks")) or 0)
                run_ticks = max(0, _safe_int(ep.get("RunTimeTicks")) or 0)
                sn = _safe_int(ep.get("ParentIndexNumber"))
                en = _safe_int(ep.get("IndexNumber"))
                ep_label = _format_episode_label(sn, en)
                out.update({
                    "resumePositionTicks": pos_ticks,
                    "resumeRuntimeTicks": run_ticks,
                    "resumeJellyfinItemId": ep_id,
                    "resumeEpisodeLabel": ep_label,
                    "resumeSeasonNumber": sn,
                    "resumeEpisodeNumber": en,
                })
            return out
        except Exception:
            return None

    # ------------------------------------------------------------------ Public API handlers

    def discover(self, category="all", media_type=None, genre_id=None, network_id=None, page=1, sort=None):
        """GET /pc/api/watch/discover"""
        cat = str(category or "all").strip().lower()
        if cat not in ("all", "movies", "tv", "library", "watchlist", "genre", "network"):
            return 400, {"error": f"Unsupported discover category: {cat}"}

        page_num = max(1, min(50, _safe_int(page) or 1))
        mtype_param = str(media_type or "").strip().lower()
        mtype = mtype_param if mtype_param in ("movie", "tv") else None
        gid = _safe_int(genre_id)
        nid = _safe_int(network_id)
        sort_key = str(sort or "").strip().lower()

        watchlist_ids = self.watchlist.id_set(user=self._active_user_key())
        try:
            lib_index = self._library_index()
        except Exception:
            lib_index = {"by_tmdb": {}, "series_tmdb": {}, "total": 0}

        if cat == "library":
            return self._discover_library(mtype=mtype, page=page_num, sort=sort_key or "recent", watchlist_ids=watchlist_ids)

        if cat == "watchlist":
            return self._discover_watchlist(lib_index=lib_index, watchlist_ids=watchlist_ids)

        # Seerr-backed discovery
        seerr_sort = {
            "popular": "popularity.desc",
            "rating": "vote_average.desc",
            "recent": "first_air_date.desc" if (cat == "tv" or mtype == "tv") else "primary_release_date.desc",
        }.get(sort_key)

        params = {"page": str(page_num)}
        forced_type = None
        genres_type = None

        if cat == "all":
            path = f"/discover/trending?{urllib.parse.urlencode(params)}"
        elif cat == "movies":
            forced_type = "movie"
            genres_type = "movie"
            if gid and gid > 0:
                params["genre"] = str(gid)
            if seerr_sort:
                params["sortBy"] = seerr_sort
            path = f"/discover/movies?{urllib.parse.urlencode(params)}"
        elif cat == "tv":
            forced_type = "tv"
            genres_type = "tv"
            if gid and gid > 0:
                params["genre"] = str(gid)
            if nid and nid > 0:
                params["network"] = str(nid)
            if seerr_sort:
                params["sortBy"] = seerr_sort
            path = f"/discover/tv?{urllib.parse.urlencode(params)}"
        elif cat == "genre":
            if not gid or gid <= 0:
                return 400, {"error": "genreId required for category=genre"}
            target_mt = mtype or "movie"
            forced_type = target_mt
            genres_type = target_mt
            if target_mt == "tv" and gid == 16:
                params["sortBy"] = seerr_sort or "popularity.desc"
                params["genre"] = "16"
                params["language"] = "ja"
                path = f"/discover/tv?{urllib.parse.urlencode(params)}"
            else:
                seg = "tv" if target_mt == "tv" else "movies"
                path = f"/discover/{seg}/genre/{gid}?{urllib.parse.urlencode(params)}"
        else:  # network
            if not nid or nid <= 0:
                return 400, {"error": "networkId required for category=network"}
            forced_type = "tv"
            genres_type = "tv"
            path = f"/discover/tv/network/{nid}?{urllib.parse.urlencode(params)}"

        try:
            f_data = _submit_ctx(_SUBTASK_EXECUTOR, self._seerr_get, path, 10)
            f_genres = _submit_ctx(_SUBTASK_EXECUTOR, self._get_genres, genres_type) if genres_type else None
            data = f_data.result()
            genres = f_genres.result() if f_genres else []
        except urllib.error.HTTPError as e:
            return 502, {"error": f"Seerr discover failed: HTTP {e.code}"}
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Seerr discover failed: {e}", 240)}

        raw_results = data.get("results") if isinstance(data, dict) else []
        items = []
        for raw in raw_results if isinstance(raw_results, list) else []:
            norm = self._normalize_seerr_item(
                raw,
                forced_type=forced_type,
                lib_index=lib_index,
                watchlist_ids=watchlist_ids,
            )
            if norm:
                items.append(norm)

        return 200, {
            "category": cat,
            "page": _safe_int(data.get("page")) or page_num,
            "totalPages": _safe_int(data.get("totalPages")) or 1,
            "totalResults": _safe_int(data.get("totalResults")) or len(items),
            "items": items,
            "genres": genres,
        }

    def _normalize_box_set(self, it):
        if not isinstance(it, dict):
            return None
        jf_id = normalize_jf_id(it.get("Id"))
        if not jf_id:
            return None
        img_tags = it.get("ImageTags") if isinstance(it.get("ImageTags"), dict) else {}
        has_bd = bool(it.get("BackdropImageTags"))
        return {
            "id": jf_id,
            "name": _clip(it.get("Name") or "Collection", 160),
            "overview": _clip(it.get("Overview") or "", 400),
            "itemCount": max(0, _safe_int(it.get("ChildCount")) or 0),
            "poster": _jf_img_url(jf_id, "Primary", max_width=400) if img_tags.get("Primary") else None,
            "backdrop": _jf_img_url(jf_id, "Backdrop", max_width=780) if has_bd else None,
            "logoUrl": _jf_img_url(jf_id, "Logo", max_width=600) if img_tags.get("Logo") else None,
        }

    def _fetch_box_sets(self, uid):
        qs = urllib.parse.urlencode({
            "Recursive": "true",
            "IncludeItemTypes": "BoxSet",
            "Fields": "Overview,ChildCount,ImageTags,BackdropImageTags",
            "SortBy": "SortName",
            "SortOrder": "Ascending",
            "Limit": "100",
        })
        data = self._jf_get(f"/Users/{uid}/Items?{qs}", timeout=8)
        raw_items = data.get("Items") if isinstance(data, dict) else []
        out = []
        for raw in raw_items if isinstance(raw_items, list) else []:
            norm = self._normalize_box_set(raw)
            if norm:
                out.append(norm)
        return out

    def _discover_library(self, mtype=None, page=1, sort="recent", watchlist_ids=None):
        page_size = 30
        start_index = (page - 1) * page_size
        include_types = "Movie" if mtype == "movie" else ("Series" if mtype == "tv" else "Movie,Series")
        if sort == "title":
            sort_by, sort_order = "SortName", "Ascending"
        elif sort == "rating":
            sort_by, sort_order = "CommunityRating,SortName", "Descending"
        else:
            sort_by, sort_order = "DateCreated,SortName", "Descending"

        collections = []
        try:
            uid = self._jf_user_id(timeout=6)
            qs = urllib.parse.urlencode({
                "IncludeItemTypes": include_types,
                "Recursive": "true",
                "Fields": "ProviderIds,Overview,Genres,CommunityRating,ProductionYear,DateCreated,ImageTags,UserData,RunTimeTicks",
                "SortBy": sort_by,
                "SortOrder": sort_order,
                "StartIndex": str(start_index),
                "Limit": str(page_size),
            })
            if page == 1 and mtype != "tv":
                f_items = _submit_ctx(_SUBTASK_EXECUTOR, self._jf_get, f"/Users/{uid}/Items?{qs}", 8)
                f_cols = _submit_ctx(_SUBTASK_EXECUTOR, self._fetch_box_sets, uid)
                data = f_items.result()
                try:
                    collections = f_cols.result()
                except Exception:
                    collections = []
            else:
                data = self._jf_get(f"/Users/{uid}/Items?{qs}", timeout=8)
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin library failed: {e}", 240)}

        raw_items = data.get("Items") if isinstance(data, dict) else []
        total = _safe_int(data.get("TotalRecordCount")) or len(raw_items or [])
        total_pages = max(1, (total + page_size - 1) // page_size)
        items = []
        for raw in raw_items or []:
            norm = self._normalize_jf_library_item(raw, watchlist_ids=watchlist_ids)
            if norm:
                items.append(norm)
        return 200, {
            "category": "library",
            "page": page,
            "totalPages": total_pages,
            "totalResults": total,
            "items": items,
            "genres": [],
            "collections": collections,
        }

    def _discover_watchlist(self, lib_index, watchlist_ids):
        saved = self.watchlist.list_items(user=self._active_user_key())
        items = []
        for entry in saved:
            tid = _safe_int(entry.get("id"))
            if not tid:
                continue
            mtype = "tv" if entry.get("mediaType") == "tv" else "movie"
            jf_id = lib_index.get("by_tmdb", {}).get((mtype, tid))
            status = "available" if jf_id else "none"
            items.append({
                "id": tid,
                "mediaType": mtype,
                "title": entry.get("title") or "Untitled",
                "year": _safe_int(entry.get("year")),
                "overview": entry.get("overview") or "",
                "poster": entry.get("poster") or (_jf_img_url(jf_id, "Primary", max_width=400) if jf_id else None),
                "backdrop": entry.get("backdrop") or (_jf_img_url(jf_id, "Backdrop", max_width=780) if jf_id else None),
                "voteAverage": _vote_avg(entry.get("voteAverage")),
                "status": status,
                "jellyfinItemId": jf_id,
                "inWatchlist": True,
                "genres": [],
            })
        return 200, {
            "category": "watchlist",
            "page": 1,
            "totalPages": 1,
            "totalResults": len(items),
            "items": items,
            "genres": [],
        }

    def get_watchlist(self):
        """GET /pc/api/watch/watchlist"""
        watchlist_ids = self.watchlist.id_set(user=self._active_user_key())
        try:
            lib_index = self._library_index()
        except Exception:
            lib_index = {"by_tmdb": {}, "series_tmdb": {}, "total": 0}
        code, res = self._discover_watchlist(lib_index=lib_index, watchlist_ids=watchlist_ids)
        if code != 200:
            return code, res
        return 200, {
            "items": res["items"],
            "ids": sorted(watchlist_ids),
            "count": len(res["items"]),
        }

    def update_watchlist(self, body):
        """POST /pc/api/watch/watchlist"""
        tid = _safe_int(body.get("id") if body.get("id") is not None else body.get("tmdbId"))
        if not tid or tid <= 0:
            return 400, {"error": "Valid id (tmdbId) is required"}
        raw_mt = str(body.get("mediaType") or "movie").strip().lower()
        if raw_mt not in ("movie", "tv"):
            return 400, {"error": "mediaType must be movie or tv"}
        action = str(body.get("action") or "toggle").strip().lower()
        if action not in ("toggle", "add", "remove"):
            return 400, {"error": "action must be toggle, add, or remove"}

        meta = {
            "title": body.get("title"),
            "year": body.get("year"),
            "poster": body.get("poster"),
            "backdrop": body.get("backdrop"),
            "overview": body.get("overview"),
            "voteAverage": body.get("voteAverage"),
        }
        # Best-effort metadata enrichment from Seerr when adding without a title
        if action != "remove" and not str(meta.get("title") or "").strip():
            try:
                code, detail = self._seerr_client_fn().details(raw_mt, tid)
                if code == 200 and isinstance(detail, dict):
                    meta["title"] = detail.get("title")
                    meta["year"] = detail.get("year")
                    meta["poster"] = detail.get("poster")
                    meta["backdrop"] = detail.get("backdrop")
                    meta["overview"] = detail.get("overview")
                    meta["voteAverage"] = detail.get("voteAverage")
            except Exception:
                pass

        in_list, count, ids = self.watchlist.mutate(tid, raw_mt, action=action, meta=meta, user=self._active_user_key())
        self.invalidate_caches(user=self._active_user_key())
        return 200, {"ok": True, "inWatchlist": in_list, "count": count, "ids": ids}

    def episodes(self, tmdb_id_raw, season_raw):
        """GET /pc/api/watch/episodes?tmdbId=<id>&season=<n>"""
        tmdb_id = _safe_int(tmdb_id_raw)
        season_num = _safe_int(season_raw)
        if not tmdb_id or tmdb_id <= 0:
            return 400, {"error": "Valid tmdbId is required"}
        if season_num is None or season_num < 0:
            return 400, {"error": "Valid season number is required"}

        def _fetch_seerr_season():
            return self._seerr_get(f"/tv/{tmdb_id}/season/{season_num}", timeout=10)

        def _fetch_jf_episodes():
            uid = self._jf_user_id(timeout=5)
            lib_index = self._library_index()
            series_id = lib_index.get("by_tmdb", {}).get(("tv", tmdb_id))
            if not series_id:
                # Direct Jellyfin lookup in case the show was added within the index cache TTL
                series_id = self._find_jf_item_by_tmdb("Series", tmdb_id, timeout=6)
            if not series_id:
                return None, []
            qs_e = urllib.parse.urlencode({
                "UserId": uid,
                "Season": str(season_num),
                "Fields": "Overview,UserData,RunTimeTicks,ProviderIds,ImageTags",
            })
            edata = self._jf_get(f"/Shows/{series_id}/Episodes?{qs_e}", timeout=8)
            eps = edata.get("Items") if isinstance(edata, dict) else []
            return series_id, (eps if isinstance(eps, list) else [])

        seerr_data = None
        seerr_err = None
        series_jf_id = None
        jf_eps_raw = []

        f_seerr = _submit_ctx(_SUBTASK_EXECUTOR, _fetch_seerr_season)
        f_jf = _submit_ctx(_SUBTASK_EXECUTOR, _fetch_jf_episodes)
        try:
            seerr_data = f_seerr.result()
        except Exception as e:
            seerr_err = e
        try:
            series_jf_id, jf_eps_raw = f_jf.result()
        except Exception:
            series_jf_id, jf_eps_raw = None, []

        if seerr_data is None and not jf_eps_raw:
            msg = f"Failed to load episodes: {seerr_err}" if seerr_err else "Season not found"
            return 502 if seerr_err else 404, {"error": _clip(msg, 240)}

        jf_by_ep = {}
        for ep in jf_eps_raw:
            if not isinstance(ep, dict):
                continue
            en = _safe_int(ep.get("IndexNumber"))
            if en is None:
                continue
            jf_by_ep[en] = ep

        episodes_out = []
        seen_ep_nums = set()

        seerr_eps = seerr_data.get("episodes") if isinstance(seerr_data, dict) else []
        for raw in seerr_eps if isinstance(seerr_eps, list) else []:
            if not isinstance(raw, dict):
                continue
            en = _safe_int(raw.get("episodeNumber"))
            if en is None:
                continue
            seen_ep_nums.add(en)
            jf_ep = jf_by_ep.get(en)
            episodes_out.append(self._merge_episode(season_num, en, raw, jf_ep, series_jf_id))

        # Include any Jellyfin-only episodes that TMDB/Seerr didn't return
        for en in sorted(jf_by_ep.keys()):
            if en in seen_ep_nums:
                continue
            episodes_out.append(self._merge_episode(season_num, en, None, jf_by_ep[en], series_jf_id))

        episodes_out.sort(key=lambda e: e["episodeNumber"])
        available_count = sum(1 for e in episodes_out if e["available"])
        season_name = (
            (seerr_data.get("name") if isinstance(seerr_data, dict) else None)
            or ("Specials" if season_num == 0 else f"Season {season_num}")
        )
        return 200, {
            "tmdbId": tmdb_id,
            "seasonNumber": season_num,
            "name": _clip(season_name, 120),
            "overview": _clip((seerr_data.get("overview") if isinstance(seerr_data, dict) else "") or "", 400),
            "seriesJellyfinId": series_jf_id,
            "availableCount": available_count,
            "totalCount": len(episodes_out),
            "episodes": episodes_out,
        }

    def _merge_episode(self, season_num, ep_num, seerr_ep, jf_ep, series_jf_id):
        seerr_ep = seerr_ep if isinstance(seerr_ep, dict) else {}
        jf_ep = jf_ep if isinstance(jf_ep, dict) else None

        jf_id = None
        played = False
        progress_pct = 0.0
        pos_ticks = 0
        run_ticks = 0
        jf_runtime_min = None

        if jf_ep is not None:
            raw_id = str(jf_ep.get("Id") or "").strip()
            if JELLYFIN_ITEM_ID_RE.match(raw_id):
                jf_id = raw_id
            ud = jf_ep.get("UserData") if isinstance(jf_ep.get("UserData"), dict) else {}
            played = bool(ud.get("Played"))
            pos_ticks = 0 if played else max(0, _safe_int(ud.get("PlaybackPositionTicks")) or 0)
            run_ticks = max(0, _safe_int(jf_ep.get("RunTimeTicks")) or 0)
            pct = 0.0 if played else _safe_float(ud.get("PlayedPercentage"))
            if pct is None and run_ticks > 0 and pos_ticks > 0:
                pct = (pos_ticks / run_ticks) * 100.0
            progress_pct = round(max(0.0, min(100.0, pct or 0.0)), 1)
            if run_ticks > 0:
                jf_runtime_min = max(1, int(round(run_ticks / TICKS_PER_SEC / 60.0)))

        still = _tmdb_img(seerr_ep.get("stillPath"), size="w500")
        if not still and jf_id:
            still = _jf_img_url(jf_id, "Primary", series_id=series_jf_id, max_width=500)

        runtime_min = _safe_int(seerr_ep.get("runtime")) or jf_runtime_min
        name = seerr_ep.get("name") or (jf_ep.get("Name") if jf_ep else None) or f"Episode {ep_num}"
        overview = seerr_ep.get("overview") or (jf_ep.get("Overview") if jf_ep else None) or ""
        air_date = seerr_ep.get("airDate") or None

        return {
            "episodeNumber": ep_num,
            "seasonNumber": season_num,
            "name": _clip(name, 160),
            "overview": _clip(overview, 320),
            "airDate": air_date,
            "still": still,
            "runtimeMinutes": runtime_min,
            "voteAverage": _vote_avg(seerr_ep.get("voteAverage")),
            "available": jf_id is not None,
            "jellyfinItemId": jf_id,
            "played": played,
            "progressPct": progress_pct,
            "positionTicks": pos_ticks,
            "runtimeTicks": run_ticks,
        }

    # ------------------------------------------------------------------ Power Pack (v2.5.0)

    def set_watched(self, body):
        """POST /pc/api/watch/watched"""
        if not isinstance(body, dict):
            return 400, {"error": "JSON object required"}
        item_id = normalize_jf_id(body.get("jellyfinItemId"))
        if not item_id:
            return 400, {"error": "Valid jellyfinItemId is required"}
        played = body.get("played")
        if not isinstance(played, bool):
            return 400, {"error": "played must be true or false"}

        try:
            uid = self._jf_user_id(timeout=5)
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin user lookup failed: {e}", 240)}

        method = "POST" if played else "DELETE"
        try:
            self._jf_request(
                method,
                f"/Users/{uid}/PlayedItems/{item_id}",
                body=None,
                timeout=8,
                include_client_meta=True,
            )
        except urllib.error.HTTPError as e:
            if e.code == 404:
                return 404, {"error": "Jellyfin item not found"}
            return 502, {"error": f"Jellyfin watched update failed: HTTP {e.code}"}
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin watched update failed: {e}", 240)}

        self.invalidate_caches(user=self._active_user_key())
        return 200, {"ok": True, "jellyfinItemId": item_id, "played": played}

    def surprise_me(self):
        """GET /pc/api/watch/surprise"""
        watchlist_ids = self.watchlist.id_set(user=self._active_user_key())
        try:
            uid = self._jf_user_id(timeout=5)
            qs = urllib.parse.urlencode({
                "IncludeItemTypes": "Movie",
                "Recursive": "true",
                "Fields": "ProviderIds,Overview,Genres,CommunityRating,ProductionYear,RunTimeTicks,UserData,ImageTags",
                "Limit": "500",
            })
            data = self._jf_get(f"/Users/{uid}/Items?{qs}", timeout=8)
        except urllib.error.HTTPError as e:
            return 502, {"error": f"Jellyfin surprise lookup failed: HTTP {e.code}"}
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin surprise lookup failed: {e}", 240)}

        raw_items = data.get("Items") if isinstance(data, dict) else []
        movies = []
        for raw in raw_items if isinstance(raw_items, list) else []:
            norm = self._normalize_jf_library_item(raw, watchlist_ids=watchlist_ids, hero_quality=True)
            if norm and norm.get("mediaType") == "movie":
                movies.append(norm)

        if not movies:
            return 404, {"error": "No movies found in Jellyfin library"}

        unwatched = [m for m in movies if not m.get("played")]
        # Prefer items with valid TMDB ID so tapping opens rich Detail screen seamlessly
        unwatched_with_tmdb = [m for m in unwatched if (m.get("id") or 0) > 0]
        all_with_tmdb = [m for m in movies if (m.get("id") or 0) > 0]
        pool = unwatched_with_tmdb or unwatched or all_with_tmdb or movies
        chosen = random.choice(pool)
        return 200, {
            "item": chosen,
            "unwatchedCount": len(unwatched),
            "totalMovies": len(movies),
        }

    def list_collections(self):
        """GET /pc/api/watch/collections"""
        try:
            uid = self._jf_user_id(timeout=5)
            cols = self._fetch_box_sets(uid)
        except urllib.error.HTTPError as e:
            return 502, {"error": f"Jellyfin collections failed: HTTP {e.code}"}
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin collections failed: {e}", 240)}
        return 200, {"collections": cols, "count": len(cols)}

    def collection_items(self, box_set_id_raw):
        """GET /pc/api/watch/collections/{boxSetId}"""
        box_id = normalize_jf_id(box_set_id_raw)
        if not box_id:
            return 400, {"error": "Valid collection ID is required"}
        watchlist_ids = self.watchlist.id_set(user=self._active_user_key())
        try:
            uid = self._jf_user_id(timeout=5)
            qs_children = urllib.parse.urlencode({
                "ParentId": box_id,
                "Fields": "ProviderIds,Overview,Genres,CommunityRating,ProductionYear,RunTimeTicks,UserData,ImageTags",
                "SortBy": "PremiereDate,ProductionYear,SortName",
                "SortOrder": "Ascending",
                "Limit": "200",
            })
            f_meta = _submit_ctx(
                _SUBTASK_EXECUTOR,
                self._jf_get,
                f"/Users/{uid}/Items/{box_id}?Fields=Overview,ChildCount,ImageTags,BackdropImageTags",
                8,
            )
            f_kids = _submit_ctx(_SUBTASK_EXECUTOR, self._jf_get, f"/Users/{uid}/Items?{qs_children}", 8)
            meta_raw = f_meta.result()
            kids_raw = f_kids.result()
        except urllib.error.HTTPError as e:
            if e.code == 404:
                return 404, {"error": "Collection not found"}
            return 502, {"error": f"Jellyfin collection lookup failed: HTTP {e.code}"}
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin collection lookup failed: {e}", 240)}

        col_meta = self._normalize_box_set(meta_raw)
        if not col_meta:
            return 404, {"error": "Collection not found"}

        raw_kids = kids_raw.get("Items") if isinstance(kids_raw, dict) else []
        items = []
        for raw in raw_kids if isinstance(raw_kids, list) else []:
            norm = self._normalize_jf_library_item(raw, watchlist_ids=watchlist_ids)
            if norm:
                items.append(norm)
        if col_meta["itemCount"] == 0 and items:
            col_meta["itemCount"] = len(items)
        return 200, {"collection": col_meta, "items": items}
