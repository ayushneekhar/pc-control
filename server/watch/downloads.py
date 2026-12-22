"""Radarr/Sonarr active download queue integration for Watch."""

import os
import re
import threading
import time

import http_pool as _http_pool

from .helpers import (
    _SUBTASK_EXECUTOR,
    _arr_image_url,
    _clip,
    _format_episode_label,
    _format_eta,
    _parse_timeleft_seconds,
    _safe_int,
    _submit_ctx,
)


class DownloadsMixin:
    """Radarr and Sonarr queue polling and download-card aggregation."""

    _ARR_KEY_CACHE_LOCK = threading.Lock()
    _ARR_KEY_CACHE = {}  # path -> (mtime_ns, key)

    @classmethod
    def _read_arr_api_key(cls, conf):
        try:
            mtime_ns = os.stat(conf).st_mtime_ns
        except OSError:
            with cls._ARR_KEY_CACHE_LOCK:
                cls._ARR_KEY_CACHE.pop(conf, None)
            raise
        with cls._ARR_KEY_CACHE_LOCK:
            cached = cls._ARR_KEY_CACHE.get(conf)
            if cached and cached[0] == mtime_ns:
                return cached[1]
        with open(conf, "r", encoding="utf-8") as f:
            m = re.search(r"<ApiKey>(\w+)</ApiKey>", f.read())
        if not m:
            return None
        key = m.group(1)
        with cls._ARR_KEY_CACHE_LOCK:
            cls._ARR_KEY_CACHE[conf] = (mtime_ns, key)
        return key

    def _fetch_arr_queue_raw(self, cat, timeout=4):
        arr = self._arr_config_fn()
        if cat not in arr:
            return []
        app, base, conf = arr[cat]
        key = self._read_arr_api_key(conf)
        if not key:
            return []
        q = "includeMovie=true" if app == "radarr" else "includeSeries=true&includeEpisode=true"
        data = _http_pool.request_json(
            "GET",
            f"{base}/api/v3/queue?pageSize=200&{q}",
            headers={"X-Api-Key": key, "Accept": "application/json"},
            timeout=timeout,
        )
        recs = data.get("records") if isinstance(data, dict) else []
        return recs if isinstance(recs, list) else []

    def _fetch_active_downloads(self, filter_tmdb=None, filter_media_type=None):
        radarr_recs = []
        sonarr_recs = []
        f_rad = _submit_ctx(_SUBTASK_EXECUTOR, self._fetch_arr_queue_raw, "radarr")
        f_son = _submit_ctx(_SUBTASK_EXECUTOR, self._fetch_arr_queue_raw, "tv-sonarr")
        try:
            radarr_recs = f_rad.result()
        except Exception:
            radarr_recs = []
        try:
            sonarr_recs = f_son.result()
        except Exception:
            sonarr_recs = []

        # Aggregate by (mediaType, tmdbId) so TV season packs show a clean unified card
        grouped = {}
        for source, recs in (("radarr", radarr_recs), ("sonarr", sonarr_recs)):
            for rec in recs:
                if not isinstance(rec, dict):
                    continue
                if source == "radarr":
                    media = rec.get("movie") if isinstance(rec.get("movie"), dict) else {}
                    mtype = "movie"
                    tid = _safe_int(media.get("tmdbId"))
                    title = media.get("title") or rec.get("title") or "Movie"
                    year = _safe_int(media.get("year"))
                    ep_label = None
                else:
                    media = rec.get("series") if isinstance(rec.get("series"), dict) else {}
                    ep = rec.get("episode") if isinstance(rec.get("episode"), dict) else {}
                    mtype = "tv"
                    tid = _safe_int(media.get("tmdbId"))
                    title = media.get("title") or rec.get("title") or "TV Show"
                    year = _safe_int(media.get("year"))
                    sn = _safe_int(ep.get("seasonNumber"))
                    en = _safe_int(ep.get("episodeNumber"))
                    ep_label = _format_episode_label(sn, en, require_season=True)

                if not tid or tid <= 0:
                    continue
                if filter_tmdb is not None and tid != filter_tmdb:
                    continue
                if filter_media_type and mtype != filter_media_type:
                    continue

                size = max(0, _safe_int(rec.get("size")) or 0)
                size_left = max(0, _safe_int(rec.get("sizeleft")) or 0)
                eta_sec = _parse_timeleft_seconds(rec.get("timeleft"))
                raw_state = str(rec.get("trackedDownloadState") or rec.get("status") or "downloading").strip().lower()
                raw_status = str(rec.get("status") or "").strip().lower()
                if raw_state in ("importpending", "importing"):
                    status = "importing"
                elif raw_status in ("queued", "delay"):
                    status = "queued"
                elif raw_status in ("paused",):
                    status = "paused"
                elif raw_status in ("warning", "failed"):
                    status = "warning"
                else:
                    status = "downloading"

                images = media.get("images")
                poster = _arr_image_url(images, "poster", "w300")
                backdrop = _arr_image_url(images, "fanart", "w780")

                gkey = (mtype, tid)
                if gkey not in grouped:
                    grouped[gkey] = {
                        "tmdbId": tid,
                        "mediaType": mtype,
                        "title": _clip(title, 160),
                        "year": year,
                        "size": size,
                        "sizeLeft": size_left,
                        "etaSeconds": eta_sec,
                        "status": status,
                        "episodeLabels": [ep_label] if ep_label else [],
                        "count": 1,
                        "poster": poster,
                        "backdrop": backdrop,
                        "source": source,
                    }
                else:
                    g = grouped[gkey]
                    g["size"] += size
                    g["sizeLeft"] += size_left
                    g["count"] += 1
                    if ep_label and ep_label not in g["episodeLabels"]:
                        g["episodeLabels"].append(ep_label)
                    if eta_sec is not None:
                        g["etaSeconds"] = max(g["etaSeconds"] or 0, eta_sec)
                    if status == "downloading":
                        g["status"] = "downloading"

        items = []
        for g in grouped.values():
            size = g["size"]
            size_left = min(g["sizeLeft"], size) if size > 0 else g["sizeLeft"]
            pct = round(((size - size_left) / size) * 100.0, 1) if size > 0 else 0.0
            pct = max(0.0, min(100.0, pct))
            ep_labels = g["episodeLabels"]
            if len(ep_labels) == 1:
                ep_label = ep_labels[0]
            elif len(ep_labels) > 1 or g["count"] > 1:
                ep_label = f"{g['count']} episodes" if g["mediaType"] == "tv" else None
            else:
                ep_label = None
            items.append({
                "tmdbId": g["tmdbId"],
                "mediaType": g["mediaType"],
                "title": g["title"],
                "year": g["year"],
                "percent": pct,
                "status": g["status"],
                "eta": _format_eta(g["etaSeconds"]),
                "etaSeconds": g["etaSeconds"],
                "sizeLeft": size_left,
                "size": size,
                "episodeLabel": ep_label,
                "poster": g["poster"],
                "backdrop": g["backdrop"],
                "source": g["source"],
            })

        items.sort(key=lambda x: (0 if x["status"] == "downloading" else 1, -x["percent"], x["title"].lower()))
        return items

    def downloads(self, tmdb_id_raw=None, media_type_raw=None):
        """GET /pc/api/watch/downloads"""
        tid = _safe_int(tmdb_id_raw) if tmdb_id_raw else None
        mt_raw = str(media_type_raw or "").strip().lower()
        mt = mt_raw if mt_raw in ("movie", "tv") else None
        items = self._fetch_active_downloads(filter_tmdb=tid, filter_media_type=mt)
        return 200, {"items": items, "ts": int(time.time())}
