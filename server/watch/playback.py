"""Playback info, progress reporting, offline download info, and upstream proxy URL builders."""

import os
import re
import secrets
import sys
import time
import urllib.error
import urllib.parse

import subsync as _subsync_mod

from .constants import (
    DIRECT_PLAY_AUDIO_CODECS,
    DIRECT_PLAY_CONTAINERS,
    DIRECT_PLAY_VIDEO_CODECS,
    JELLYFIN_MEDIA_SOURCE_ID_RE,
    PLAYER_DEVICE_ID,
    QUALITY_PRESETS,
    TEXT_SUBTITLE_CODECS,
    TICKS_PER_SEC,
    USERDATA_PROGRESS_THROTTLE_SEC,
    USERDATA_WRITE_CACHE_MAX_ITEMS,
    USERDATA_WRITE_CACHE_TTL_SEC,
)
from .helpers import (
    _SUBTASK_EXECUTOR,
    _build_device_profile,
    _clip,
    _estimate_transcode_size_bytes,
    _format_episode_label,
    _jf_img_url,
    _mime_for_container,
    _parse_provider_tmdb,
    _put_bounded_ttl_cache,
    _safe_int,
    _sanitize_filename,
    _submit_ctx,
    normalize_jf_id,
    normalize_media_source_id,
    parse_chapters,
    parse_trickplay_info,
    sanitize_upstream_query,
    summarize_media_sources,
)

_select_media_source = _subsync_mod.select_media_source

_PLAYBACK_ITEM_FIELDS = (
    "MediaSources,MediaStreams,Chapters,Overview,ProviderIds,"
    "ImageTags,ParentBackdropItemId,SeriesId,UserData,RunTimeTicks,Trickplay"
)
_DOWNLOAD_ITEM_FIELDS = (
    "MediaSources,MediaStreams,Path,Overview,ProviderIds,"
    "ImageTags,ParentBackdropItemId,SeriesId,RunTimeTicks"
)


class PlaybackMixin:
    """Native playback resolution, progress reporting, offline downloads, and proxy URLs."""

    def _resolve_playable_item(
        self,
        uid,
        jellyfin_item_id=None,
        tmdb_id=None,
        media_type=None,
        season=None,
        episode=None,
        prefetch_fields=None,
    ):
        """Resolve a playable Movie or Episode to (item_id, prefetched_item_or_None)."""
        raw_id = normalize_jf_id(jellyfin_item_id)
        if raw_id:
            # Verify whether the provided ID is a Series; if not, reuse the fetched item when fields were requested.
            try:
                path = f"/Users/{uid}/Items/{raw_id}"
                if prefetch_fields:
                    path = f"{path}?Fields={prefetch_fields}"
                it = self._jf_get(path, timeout=8 if prefetch_fields else 6)
                if isinstance(it, dict):
                    if str(it.get("Type") or "") == "Series":
                        ep_id = self._resolve_series_episode_id(uid, raw_id, season=season, episode=episode)
                        if ep_id:
                            return ep_id, None
                    elif prefetch_fields and it.get("Id"):
                        return raw_id, it
            except Exception:
                pass
            return raw_id, None

        tid = _safe_int(tmdb_id)
        if not tid or tid <= 0:
            return None, None

        mt = "tv" if str(media_type or "").strip().lower() in ("tv", "series", "episode") else "movie"
        try:
            lib_index = self._library_index()
        except Exception:
            lib_index = {"by_tmdb": {}, "series_tmdb": {}, "total": 0}

        jf_id = lib_index.get("by_tmdb", {}).get((mt, tid))
        if not jf_id:
            include_type = "Series" if mt == "tv" else "Movie"
            jf_id = self._find_jf_item_by_tmdb(include_type, tid, timeout=6)

        if not jf_id:
            return None, None
        if mt == "tv":
            return self._resolve_series_episode_id(uid, jf_id, season=season, episode=episode), None
        return jf_id, None

    def _resolve_playable_item_id(self, uid, jellyfin_item_id=None, tmdb_id=None, media_type=None, season=None, episode=None):
        """Resolve a playable Jellyfin Movie or Episode item ID."""
        item_id, _ = self._resolve_playable_item(
            uid,
            jellyfin_item_id=jellyfin_item_id,
            tmdb_id=tmdb_id,
            media_type=media_type,
            season=season,
            episode=episode,
        )
        return item_id

    def _resolve_series_episode(self, uid, series_id, season=None, episode=None):
        """Resolve a TV series to (episode_id, resume_position_ticks).
        Prefers explicit season/episode if provided, then an in-progress (resumable) episode
        of the series, then NextUp (with EnableResumable=true), then the first episode."""
        norm_series_id = normalize_jf_id(series_id)

        def _extract_ep_resume(ep):
            if not isinstance(ep, dict):
                return None, None
            eid = normalize_jf_id(ep.get("Id"))
            if not eid:
                return None, None
            ud = ep.get("UserData") if isinstance(ep.get("UserData"), dict) else {}
            played = bool(ud.get("Played"))
            pos_ticks = 0 if played else max(0, _safe_int(ud.get("PlaybackPositionTicks")) or 0)
            return eid, (pos_ticks if pos_ticks > 0 else None)

        sn = _safe_int(season)
        en = _safe_int(episode)
        if sn is not None and en is not None:
            qs = urllib.parse.urlencode({"UserId": uid, "Season": str(sn), "Fields": "UserData"})
            edata = self._jf_get(f"/Shows/{series_id}/Episodes?{qs}", timeout=6)
            for ep in (edata.get("Items") if isinstance(edata, dict) else []) or []:
                if isinstance(ep, dict) and _safe_int(ep.get("IndexNumber")) == en:
                    eid, pos_ticks = _extract_ep_resume(ep)
                    if eid:
                        return eid, pos_ticks

        # Prefer an in-progress (resumable) episode of this series first
        try:
            qs_res = urllib.parse.urlencode({
                "ParentId": series_id,
                "IncludeItemTypes": "Episode",
                "Recursive": "true",
                "Limit": "1",
                "Fields": "UserData",
            })
            rdata = self._jf_get(f"/Users/{uid}/Items/Resume?{qs_res}", timeout=6)
            ritems = rdata.get("Items") if isinstance(rdata, dict) else []
            for ep in ritems if isinstance(ritems, list) else []:
                if not isinstance(ep, dict):
                    continue
                ep_type = str(ep.get("Type") or "").strip()
                if ep_type and ep_type != "Episode":
                    continue
                ep_series = normalize_jf_id(ep.get("SeriesId"))
                if ep_series and norm_series_id and ep_series != norm_series_id:
                    continue
                eid, pos_ticks = _extract_ep_resume(ep)
                if eid:
                    return eid, pos_ticks
        except Exception:
            pass

        # Next, try NextUp for this series (including resumable episodes if Jellyfin returns them)
        try:
            qs_nu = urllib.parse.urlencode({
                "UserId": uid,
                "SeriesId": series_id,
                "Limit": "1",
                "EnableResumable": "true",
                "Fields": "UserData",
            })
            nu = self._jf_get(f"/Shows/NextUp?{qs_nu}", timeout=6)
            nu_items = nu.get("Items") if isinstance(nu, dict) else []
            for ep in nu_items if isinstance(nu_items, list) else []:
                if not isinstance(ep, dict):
                    continue
                ep_series = normalize_jf_id(ep.get("SeriesId"))
                if ep_series and norm_series_id and ep_series != norm_series_id:
                    continue
                eid, pos_ticks = _extract_ep_resume(ep)
                if eid:
                    return eid, pos_ticks
        except Exception:
            pass

        # Fallback: first episode of the series
        qs_all = urllib.parse.urlencode({"UserId": uid, "Limit": "50", "Fields": "UserData"})
        all_eps = self._jf_get(f"/Shows/{series_id}/Episodes?{qs_all}", timeout=6)
        ep_items = all_eps.get("Items") if isinstance(all_eps, dict) else []
        for ep in ep_items if isinstance(ep_items, list) else []:
            eid, pos_ticks = _extract_ep_resume(ep)
            if eid:
                return eid, pos_ticks
        return None, None

    def _resolve_series_episode_id(self, uid, series_id, season=None, episode=None):
        ep_id, _ = self._resolve_series_episode(uid, series_id, season=season, episode=episode)
        return ep_id

    def _build_hls_url(self, item_id, media_source_id, play_session_id, max_bitrate, max_width=None, audio_bitrate=192_000, audio_stream_index=None):
        eff_audio = min(int(audio_bitrate or 192_000), max(64_000, int(max_bitrate) // 4))
        video_bitrate = max(300_000, int(max_bitrate) - eff_audio)
        params = {
            "MediaSourceId": media_source_id,
            "VideoCodec": "h264",
            "AudioCodec": "aac",
            "VideoBitrate": str(video_bitrate),
            "AudioBitrate": str(eff_audio),
            "SegmentContainer": "ts",
            "SegmentLength": "6",
            "MinSegments": "2",
            "PlaySessionId": play_session_id,
            "DeviceId": PLAYER_DEVICE_ID,
            "TranscodingMaxAudioChannels": "2",
            "RequireAvc": "false",
            "EnableAudioVbrEncoding": "true",
        }
        if max_width:
            params["MaxWidth"] = str(int(max_width))
        if audio_stream_index is not None:
            params["AudioStreamIndex"] = str(int(audio_stream_index))
        return f"/pc/api/watch/stream/{item_id}/master.m3u8?{urllib.parse.urlencode(params)}"

    def _find_next_episode(self, uid, series_id, current_item_id, current_season, current_episode):
        if not series_id:
            return None
        try:
            qs = urllib.parse.urlencode({
                "UserId": uid,
                "Fields": "ImageTags,Overview,RunTimeTicks",
            })
            data = self._jf_get(f"/Shows/{series_id}/Episodes?{qs}", timeout=6)
            raw_eps = data.get("Items") if isinstance(data, dict) else []
            if not isinstance(raw_eps, list) or not raw_eps:
                return None

            # Sort regular seasons before specials (or keep Jellyfin order)
            def _sort_key(ep):
                sn = _safe_int(ep.get("ParentIndexNumber"))
                en = _safe_int(ep.get("IndexNumber"))
                return (1 if sn == 0 else 0, sn if sn is not None else 9999, en if en is not None else 9999)

            eps = [ep for ep in raw_eps if isinstance(ep, dict) and normalize_jf_id(ep.get("Id"))]
            eps.sort(key=_sort_key)

            next_ep = None
            for idx, ep in enumerate(eps):
                eid = normalize_jf_id(ep.get("Id"))
                if eid == current_item_id:
                    if idx + 1 < len(eps):
                        next_ep = eps[idx + 1]
                    break
            if next_ep is None and current_season is not None and current_episode is not None:
                for ep in eps:
                    sn = _safe_int(ep.get("ParentIndexNumber"))
                    en = _safe_int(ep.get("IndexNumber"))
                    if sn is None or en is None or sn == 0:
                        continue
                    if (sn == current_season and en > current_episode) or sn > current_season:
                        next_ep = ep
                        break

            if next_ep is None:
                return None
            nid = normalize_jf_id(next_ep.get("Id"))
            img_tags = next_ep.get("ImageTags") if isinstance(next_ep.get("ImageTags"), dict) else {}
            still_url = (
                _jf_img_url(nid, "Primary", series_id=series_id, max_width=720)
                if img_tags.get("Primary")
                else _jf_img_url(series_id, "Backdrop", max_width=720)
            )
            return {
                "jellyfinItemId": nid,
                "title": _clip(next_ep.get("Name") or "Next episode", 160),
                "seasonNumber": _safe_int(next_ep.get("ParentIndexNumber")),
                "episodeNumber": _safe_int(next_ep.get("IndexNumber")),
                "stillUrl": still_url,
            }
        except Exception:
            return None

    def _extract_item_media_context(self, uid, item, media_source):
        item_id = normalize_jf_id(item.get("Id"))
        itype = str(item.get("Type") or "")
        is_episode = itype == "Episode"
        series_id = normalize_jf_id(item.get("SeriesId")) if is_episode else None
        sn = _safe_int(item.get("ParentIndexNumber")) if is_episode else None
        en = _safe_int(item.get("IndexNumber")) if is_episode else None

        if is_episode:
            title = _clip(item.get("SeriesName") or item.get("Name") or "Untitled", 160)
            ep_name = _clip(item.get("Name") or "", 140)
            subtitle = _format_episode_label(sn, en, ep_name or None)
            media_type = "episode"
            img_tags = item.get("ImageTags") if isinstance(item.get("ImageTags"), dict) else {}
            parent_bd = normalize_jf_id(item.get("ParentBackdropItemId"))
            still_url = (
                _jf_img_url(item_id, "Primary", series_id=series_id, max_width=720)
                if img_tags.get("Primary")
                else _jf_img_url(parent_bd or series_id or item_id, "Backdrop", series_id=series_id, max_width=720)
            )
            backdrop_url = _jf_img_url(parent_bd or series_id or item_id, "Backdrop", max_width=1280)
            poster_url = _jf_img_url(series_id or item_id, "Primary", max_width=400)
        else:
            title = _clip(item.get("Name") or "Untitled", 160)
            yr = _safe_int(item.get("ProductionYear"))
            subtitle = str(yr) if yr else None
            media_type = "movie"
            has_bd = bool(item.get("BackdropImageTags"))
            backdrop_url = _jf_img_url(item_id, "Backdrop" if has_bd else "Primary", max_width=1280)
            still_url = _jf_img_url(item_id, "Backdrop" if has_bd else "Primary", max_width=720)
            poster_url = _jf_img_url(item_id, "Primary", max_width=400)

        tmdb_id = None
        if is_episode and series_id:
            try:
                tmdb_id = self._library_index().get("series_tmdb", {}).get(series_id)
            except Exception:
                tmdb_id = None
        if not tmdb_id:
            tmdb_id = _parse_provider_tmdb(item.get("ProviderIds"))

        ms_id = normalize_media_source_id((media_source or {}).get("Id")) or item_id

        streams = (media_source or {}).get("MediaStreams")
        if not isinstance(streams, list):
            streams = item.get("MediaStreams") if isinstance(item.get("MediaStreams"), list) else []

        audio_tracks = []
        subtitle_tracks = []
        video_codec = ""
        default_audio_codec = ""
        found_default_audio = False
        for st in streams:
            if not isinstance(st, dict):
                continue
            stype = str(st.get("Type") or "")
            idx = _safe_int(st.get("Index"))
            if idx is None or idx < 0:
                continue
            codec = str(st.get("Codec") or "").strip().lower()
            if stype == "Video" and not video_codec:
                video_codec = codec
            elif stype == "Audio":
                is_def = bool(st.get("IsDefault"))
                if (is_def and not found_default_audio) or not default_audio_codec:
                    default_audio_codec = codec
                    if is_def:
                        found_default_audio = True
                lang = str(st.get("Language") or "").strip()
                disp = str(st.get("DisplayTitle") or st.get("Title") or "").strip()
                if not disp:
                    disp = " · ".join(p for p in (lang.upper() if lang else "Audio", codec.upper() if codec else "") if p)
                audio_tracks.append({
                    "index": idx,
                    "language": lang,
                    "displayTitle": _clip(disp, 120),
                    "codec": codec,
                    "channels": _safe_int(st.get("Channels")),
                    "isDefault": is_def,
                })
            elif stype == "Subtitle":
                is_text = bool(st.get("IsTextSubtitleStream")) or codec in TEXT_SUBTITLE_CODECS
                if not is_text:
                    continue
                lang = str(st.get("Language") or "").strip()
                disp = str(st.get("DisplayTitle") or st.get("Title") or "").strip()
                if not disp:
                    disp = lang.upper() if lang else f"Subtitle {idx}"
                is_ext = bool(st.get("IsExternal"))
                sub_rev = None
                if is_ext:
                    sp = str(st.get("Path") or "").strip()
                    if sp:
                        try:
                            stat_res = os.stat(sp)
                            sub_rev = f"{int(stat_res.st_mtime_ns)}:{int(stat_res.st_size)}"
                        except OSError:
                            sub_rev = None
                sub_entry = {
                    "index": idx,
                    "language": lang,
                    "displayTitle": _clip(disp, 120),
                    "codec": codec,
                    "isExternal": is_ext,
                    "isDefault": bool(st.get("IsDefault")),
                    "isForced": bool(st.get("IsForced")),
                    "deliveryUrl": f"/pc/api/watch/subtitles/{item_id}/{ms_id}/{idx}.vtt",
                }
                if sub_rev is not None:
                    sub_entry["revision"] = sub_rev
                subtitle_tracks.append(sub_entry)

        return {
            "jellyfinItemId": item_id,
            "mediaSourceId": ms_id,
            "title": title,
            "subtitle": subtitle,
            "mediaType": media_type,
            "tmdbId": tmdb_id,
            "seriesId": series_id,
            "seasonNumber": sn,
            "episodeNumber": en,
            "backdropUrl": backdrop_url,
            "stillUrl": still_url,
            "posterUrl": poster_url,
            "audioTracks": audio_tracks,
            "subtitleTracks": subtitle_tracks,
            "videoCodec": video_codec,
            "defaultAudioCodec": default_audio_codec,
        }

    def _resolve_lan_context(self):
        """Resolve (lan_base_url, server_id, access_token) for direct LAN media access, or None."""
        try:
            watch_pkg = sys.modules.get(__package__)
            address = watch_pkg.lan_ipv4() if watch_pkg is not None else None
            origin = urllib.parse.urlsplit(self._jellyfin_url_fn())
            if not address or origin.hostname not in ("localhost", "127.0.0.1", "::1") or origin.scheme != "http":
                return None
            server_id = self._jf_server_id(timeout=2)
            if not server_id:
                return None
            token = self.get_user_access_token()
            base = f"http://{address}:{origin.port or 80}{origin.path.rstrip('/')}"
            return base, server_id, token
        except Exception:
            # Optional LAN discovery or user authentication must never block proxy playback.
            return None

    def _lan_media(self, item_id, source_id, lan_ctx=None):
        ctx = lan_ctx if lan_ctx is not None else self._resolve_lan_context()
        if not ctx:
            return {}
        base, server_id, token = ctx
        query = urllib.parse.urlencode({"mediaSourceId": source_id, "static": "true"})
        return {
            "lanBaseUrl": base,
            "lanDirectUrl": f"{base}/Videos/{item_id}/stream?{query}",
            "lanServerId": server_id,
            "lanToken": token,
        }

    def playback_info(self, body):
        """POST /pc/api/watch/playback-info (Tailscale-only)"""
        if not isinstance(body, dict):
            return 400, {"error": "JSON object required"}

        try:
            uid = self._jf_user_id(timeout=5)
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin user lookup failed: {e}", 240)}

        try:
            item_id, prefetched_item = self._resolve_playable_item(
                uid,
                jellyfin_item_id=body.get("jellyfinItemId"),
                tmdb_id=body.get("tmdbId"),
                media_type=body.get("mediaType"),
                season=body.get("season") if body.get("season") is not None else body.get("seasonNumber"),
                episode=body.get("episode") if body.get("episode") is not None else body.get("episodeNumber"),
                prefetch_fields=_PLAYBACK_ITEM_FIELDS,
            )
        except urllib.error.HTTPError as e:
            return 502, {"error": f"Jellyfin lookup failed: HTTP {e.code}"}
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin lookup failed: {e}", 240)}

        if not item_id:
            return 404, {"error": "Playable item not found in Jellyfin library"}

        raw_bitrate = _safe_int(body.get("maxBitrate"))
        requested_bitrate = raw_bitrate if (raw_bitrate is not None and raw_bitrate > 0) else 8_000_000
        req_audio_idx = _safe_int(body.get("audioStreamIndex"))
        req_ms_id = normalize_media_source_id(body.get("mediaSourceId"))

        pb_payload = {
            "UserId": uid,
            "MaxStreamingBitrate": requested_bitrate,
            "DeviceProfile": _build_device_profile(requested_bitrate),
        }
        if req_audio_idx is not None and req_audio_idx >= 0:
            pb_payload["AudioStreamIndex"] = req_audio_idx
        if req_ms_id:
            pb_payload["MediaSourceId"] = req_ms_id

        segments = []
        lan_ctx = None
        f_next_ep = None
        try:
            f_item = (
                None
                if prefetched_item is not None
                else _submit_ctx(
                    _SUBTASK_EXECUTOR,
                    self._jf_get,
                    f"/Users/{uid}/Items/{item_id}?Fields={_PLAYBACK_ITEM_FIELDS}",
                    8,
                )
            )
            f_pb = _submit_ctx(
                _SUBTASK_EXECUTOR,
                self._jf_request,
                "POST",
                f"/Items/{item_id}/PlaybackInfo?UserId={uid}",
                pb_payload,
                10,
                True,
            )
            f_segs = _submit_ctx(_SUBTASK_EXECUTOR, self.get_media_segments, item_id, uid, True)
            f_lan = _submit_ctx(_SUBTASK_EXECUTOR, self._resolve_lan_context)
            if (
                prefetched_item is not None
                and str(prefetched_item.get("Type") or "") == "Episode"
                and normalize_jf_id(prefetched_item.get("SeriesId"))
            ):
                f_next_ep = _submit_ctx(
                    _SUBTASK_EXECUTOR,
                    self._find_next_episode,
                    uid,
                    normalize_jf_id(prefetched_item.get("SeriesId")),
                    item_id,
                    _safe_int(prefetched_item.get("ParentIndexNumber")),
                    _safe_int(prefetched_item.get("IndexNumber")),
                )

            item = prefetched_item if prefetched_item is not None else f_item.result()
            pb = f_pb.result()
            try:
                segments = f_segs.result() or []
            except Exception:
                segments = []
            try:
                lan_ctx = f_lan.result()
            except Exception:
                lan_ctx = None
        except urllib.error.HTTPError as e:
            if e.code == 404:
                return 404, {"error": "Jellyfin item not found"}
            return 502, {"error": f"Jellyfin playback info failed: HTTP {e.code}"}
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin playback info failed: {e}", 240)}

        if not isinstance(item, dict) or not item.get("Id"):
            return 404, {"error": "Jellyfin item not found"}

        media_sources = pb.get("MediaSources") if isinstance(pb, dict) else None
        if not isinstance(media_sources, list) or not media_sources:
            media_sources = item.get("MediaSources") if isinstance(item.get("MediaSources"), list) else []
        all_item_sources = item.get("MediaSources") if isinstance(item.get("MediaSources"), list) else media_sources
        summarized_sources = summarize_media_sources(all_item_sources or media_sources)
        ms = _select_media_source({"MediaSources": media_sources}, media_source_id=req_ms_id)
        if not ms and req_ms_id:
            ms = _select_media_source({"MediaSources": all_item_sources}, media_source_id=req_ms_id)

        play_session_id = str((pb.get("PlaySessionId") if isinstance(pb, dict) else None) or secrets.token_hex(16))
        ctx = self._extract_item_media_context(uid, item, ms)

        audio_tracks = ctx["audioTracks"]
        selected_audio_idx = req_audio_idx
        if selected_audio_idx is None:
            default_audio = next((a for a in audio_tracks if a["isDefault"]), audio_tracks[0] if audio_tracks else None)
            if default_audio is not None:
                selected_audio_idx = default_audio["index"]

        direct_url = f"/pc/api/watch/stream/{item_id}/direct?{urllib.parse.urlencode({'mediaSourceId': ctx['mediaSourceId']})}"
        quality_options = []
        hls_by_bitrate = {}
        for preset in QUALITY_PRESETS:
            if preset["id"] == "original":
                quality_options.append({
                    "id": "original",
                    "label": preset["label"],
                    "maxBitrate": 0,
                    "maxWidth": None,
                    "streamUrl": direct_url,
                    "isHls": False,
                })
            else:
                hls_u = self._build_hls_url(
                    item_id=item_id,
                    media_source_id=ctx["mediaSourceId"],
                    play_session_id=play_session_id,
                    max_bitrate=preset["maxBitrate"],
                    max_width=preset["maxWidth"],
                    audio_bitrate=preset["audioBitrate"],
                    audio_stream_index=selected_audio_idx,
                )
                hls_by_bitrate[preset["maxBitrate"]] = hls_u
                quality_options.append({
                    "id": preset["id"],
                    "label": preset["label"],
                    "maxBitrate": preset["maxBitrate"],
                    "maxWidth": preset["maxWidth"],
                    "streamUrl": hls_u,
                    "isHls": True,
                })

        # Primary hlsUrl matches requested_bitrate (or 8 Mbps 1080p default)
        if requested_bitrate in hls_by_bitrate:
            hls_url = hls_by_bitrate[requested_bitrate]
        else:
            max_w = 1920 if requested_bitrate >= 6_000_000 else (1280 if requested_bitrate >= 2_500_000 else 854)
            hls_url = self._build_hls_url(
                item_id=item_id,
                media_source_id=ctx["mediaSourceId"],
                play_session_id=play_session_id,
                max_bitrate=requested_bitrate,
                max_width=max_w,
                audio_stream_index=selected_audio_idx,
            )

        container = str(ms.get("Container") or "").strip().lower().split(",")[0]
        can_direct_play = (
            (not container or container in DIRECT_PLAY_CONTAINERS)
            and (not ctx["videoCodec"] or ctx["videoCodec"] in DIRECT_PLAY_VIDEO_CODECS)
            and (not ctx["defaultAudioCodec"] or ctx["defaultAudioCodec"] in DIRECT_PLAY_AUDIO_CODECS)
        )
        recommended_quality = "original" if (raw_bitrate in (None, 0) and can_direct_play) else (
            "480p" if requested_bitrate <= 1_500_000
            else ("720p" if requested_bitrate <= 4_000_000 else ("original" if can_direct_play else "1080p"))
        )

        ud = item.get("UserData") if isinstance(item.get("UserData"), dict) else {}
        runtime_ticks = max(0, _safe_int(ms.get("RunTimeTicks")) or _safe_int(item.get("RunTimeTicks")) or 0)
        resume_ticks = 0 if ud.get("Played") else max(0, _safe_int(ud.get("PlaybackPositionTicks")) or 0)

        chapters = parse_chapters(item, item_id, sort=False)

        next_ep = None
        if f_next_ep is not None:
            try:
                next_ep = f_next_ep.result()
            except Exception:
                next_ep = None
        elif ctx["mediaType"] == "episode" and ctx["seriesId"]:
            next_ep = self._find_next_episode(
                uid=uid,
                series_id=ctx["seriesId"],
                current_item_id=item_id,
                current_season=ctx["seasonNumber"],
                current_episode=ctx["episodeNumber"],
            )

        trickplay = parse_trickplay_info(item, item_id, media_source_id=ctx["mediaSourceId"])
        # Never inject TV `.offset.srt` store offsets into /playback-info (Web & Android render live
        # in-memory VTT offsets, so injecting a baked `.offset.srt` offset would double-apply or affect
        # unrelated tracks).
        sub_offset_sec = 0.0

        return 200, {
            "jellyfinItemId": item_id,
            "mediaSourceId": ctx["mediaSourceId"],
            "mediaSources": summarized_sources,
            "playSessionId": play_session_id,
            "title": ctx["title"],
            "subtitle": ctx["subtitle"],
            "mediaType": ctx["mediaType"],
            "tmdbId": ctx["tmdbId"],
            "seriesId": ctx["seriesId"],
            "seasonNumber": ctx["seasonNumber"],
            "episodeNumber": ctx["episodeNumber"],
            "backdropUrl": ctx["backdropUrl"],
            "posterUrl": ctx["posterUrl"],
            "runtimeTicks": runtime_ticks,
            "resumePositionTicks": resume_ticks,
            "hlsUrl": hls_url,
            "directStreamUrl": direct_url,
            **self._lan_media(item_id, ctx["mediaSourceId"], lan_ctx=lan_ctx),
            "recommendedQualityId": recommended_quality,
            "qualityOptions": quality_options,
            "audioTracks": audio_tracks,
            "subtitleTracks": ctx["subtitleTracks"],
            "subtitleOffsetSeconds": sub_offset_sec,
            "chapters": chapters,
            "nextEpisode": next_ep,
            "segments": segments,
            "trickplay": trickplay,
        }

    def report_progress(self, body):
        """POST /pc/api/watch/progress"""
        if not isinstance(body, dict):
            return 400, {"error": "JSON object required"}

        item_id = normalize_jf_id(body.get("jellyfinItemId"))
        if not item_id:
            return 400, {"error": "Valid jellyfinItemId is required"}

        event = str(body.get("event") or "progress").strip().lower()
        if event not in ("start", "progress", "stop"):
            return 400, {"error": "event must be start, progress, or stop"}

        pos_ticks = max(0, _safe_int(body.get("positionTicks")) or 0)
        runtime_ticks = max(0, _safe_int(body.get("runtimeTicks")) or 0)
        # Android distinguishes STATE_ENDED from Back in the credits. Keep the
        # percentage heuristic for existing clients that cannot signal completion.
        completed = body.get("completed")
        is_complete = (event == "stop" and completed) if isinstance(completed, bool) else (
            runtime_ticks > 0 and pos_ticks >= runtime_ticks * 0.90
        )
        if is_complete and runtime_ticks and completed is True:
            pos_ticks = runtime_ticks
        is_paused = bool(body.get("isPaused", False))
        media_source_id = normalize_media_source_id(body.get("mediaSourceId")) or item_id
        play_session_id = str(body.get("playSessionId") or "").strip()[:128]

        try:
            uid = self._jf_user_id(timeout=5)
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin user lookup failed: {e}", 240)}

        jf_payload = {
            "ItemId": item_id,
            "MediaSourceId": media_source_id,
            "PositionTicks": pos_ticks,
            "IsPaused": is_paused,
            "CanSeek": True,
            "PlayMethod": "DirectStream",
        }
        if play_session_id:
            jf_payload["PlaySessionId"] = play_session_id

        endpoint = {
            "start": "/Sessions/Playing",
            "progress": "/Sessions/Playing/Progress",
            "stop": "/Sessions/Playing/Stopped",
        }[event]
        if event == "progress":
            jf_payload["EventName"] = "pause" if is_paused else "timeupdate"

        session_ok = False
        session_err = None
        try:
            self._jf_request("POST", endpoint, body=jf_payload, timeout=6, include_client_meta=True)
            session_ok = True
        except Exception as e:
            session_err = e

        marked_played = False

        # Persist UserData directly for the active Jellyfin user so Continue Watching & Resume timestamps
        # always stick even if Jellyfin ignores /Sessions/Playing/* updates.
        user_key = self._active_user_key()
        ud_key = (user_key, item_id)
        userdata_ok = False
        should_write_userdata = event == "stop" or (event == "progress" and is_paused)
        if event == "progress" and not should_write_userdata:
            now_ts = time.time()
            with self._lock:
                prev_ts, prev_pos = self._userdata_last_write.get(ud_key, (0.0, -1))
                if (now_ts - prev_ts) >= USERDATA_PROGRESS_THROTTLE_SEC or abs(pos_ticks - prev_pos) >= (5 * TICKS_PER_SEC):
                    should_write_userdata = True

        if should_write_userdata:
            try:
                data = {"Played": is_complete, "PlaybackPositionTicks": 0 if is_complete else pos_ticks}
                try:
                    self._jf_request(
                        "POST", f"/UserItems/{item_id}/UserData?userId={uid}",
                        body=data, timeout=6, include_client_meta=True,
                    )
                except urllib.error.HTTPError as exc:
                    if exc.code not in (404, 405):
                        raise
                    self._jf_request(
                        "POST", f"/Users/{uid}/Items/{item_id}/UserData",
                        body=data, timeout=6, include_client_meta=True,
                    )
                userdata_ok = True
                if is_complete:
                    marked_played = True
                    try:
                        self._jf_request(
                            "POST", f"/Users/{uid}/PlayedItems/{item_id}",
                            body=None, timeout=6, include_client_meta=True,
                        )
                    except Exception:
                        pass
                with self._lock:
                    _put_bounded_ttl_cache(
                        self._userdata_last_write,
                        ud_key,
                        0 if is_complete else pos_ticks,
                        USERDATA_WRITE_CACHE_TTL_SEC,
                        USERDATA_WRITE_CACHE_MAX_ITEMS,
                    )
            except Exception:
                pass

        if event == "stop":
            if play_session_id:
                try:
                    qs = urllib.parse.urlencode({
                        "DeviceId": PLAYER_DEVICE_ID,
                        "PlaySessionId": play_session_id,
                    })
                    self._jf_request("DELETE", f"/Videos/ActiveEncodings?{qs}", timeout=4, include_client_meta=True)
                except Exception:
                    pass
            self.invalidate_tv_item_metadata(item_id)
            self.invalidate_caches(user=user_key)
        elif userdata_ok:
            # Ensure Watch home reflects fresh resume timestamps on return
            self.invalidate_tv_item_metadata(item_id)
            self.invalidate_caches(user=user_key)

        if not session_ok and not userdata_ok and session_err is not None:
            return 502, {"error": _clip(f"Jellyfin progress report failed: {session_err}", 240)}

        return 200, {
            "ok": True,
            "event": event,
            "jellyfinItemId": item_id,
            "positionTicks": 0 if marked_played else pos_ticks,
            "markedPlayed": marked_played,
            "userdataPersisted": userdata_ok,
        }

    def download_info(
        self,
        jellyfin_item_id_raw=None,
        tmdb_id_raw=None,
        media_type_raw=None,
        season_raw=None,
        episode_raw=None,
        media_source_id_raw=None,
    ):
        """GET /pc/api/watch/download-info?jellyfinItemId=<id> (Tailscale-only)"""
        try:
            uid = self._jf_user_id(timeout=5)
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin user lookup failed: {e}", 240)}

        try:
            item_id, prefetched_item = self._resolve_playable_item(
                uid,
                jellyfin_item_id=jellyfin_item_id_raw,
                tmdb_id=tmdb_id_raw,
                media_type=media_type_raw,
                season=season_raw,
                episode=episode_raw,
                prefetch_fields=_DOWNLOAD_ITEM_FIELDS,
            )
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin lookup failed: {e}", 240)}

        if not item_id:
            return 404, {"error": "Downloadable item not found in Jellyfin library"}

        f_trans = _submit_ctx(_SUBTASK_EXECUTOR, self.is_transcoder_available)
        f_lan = _submit_ctx(_SUBTASK_EXECUTOR, self._resolve_lan_context)

        if prefetched_item is not None:
            item = prefetched_item
        else:
            try:
                item = self._jf_get(f"/Users/{uid}/Items/{item_id}?Fields={_DOWNLOAD_ITEM_FIELDS}", timeout=8)
            except urllib.error.HTTPError as e:
                if e.code == 404:
                    return 404, {"error": "Jellyfin item not found"}
                return 502, {"error": f"Jellyfin download info failed: HTTP {e.code}"}
            except (OSError, ValueError) as e:
                return 502, {"error": _clip(f"Jellyfin download info failed: {e}", 240)}

        if not isinstance(item, dict) or not item.get("Id"):
            return 404, {"error": "Jellyfin item not found"}

        media_sources = item.get("MediaSources") if isinstance(item.get("MediaSources"), list) else []
        req_ms_id = normalize_media_source_id(media_source_id_raw)
        ms = _select_media_source(item, media_source_id=req_ms_id)
        ctx = self._extract_item_media_context(uid, item, ms)

        raw_path = str(ms.get("Path") or item.get("Path") or "").strip()
        container = str(ms.get("Container") or "").strip().lower().split(",")[0]
        if not container and raw_path:
            _, ext = os.path.splitext(raw_path)
            container = ext.lstrip(".").lower()
        if not container:
            container = "mp4"

        if raw_path:
            file_name = _sanitize_filename(os.path.basename(raw_path), default_ext=container)
        else:
            base_label = f"{ctx['title']} {ctx['subtitle']}" if ctx["subtitle"] else ctx["title"]
            file_name = _sanitize_filename(f"{base_label}.{container}", default_ext=container)

        size_bytes = max(0, _safe_int(ms.get("Size")) or 0)
        if size_bytes == 0 and raw_path and os.path.isfile(raw_path):
            try:
                size_bytes = os.path.getsize(raw_path)
            except OSError:
                size_bytes = 0

        mime_type = _mime_for_container(container, file_name)
        download_url = f"/pc/api/watch/download/{item_id}?{urllib.parse.urlencode({'mediaSourceId': ctx['mediaSourceId']})}"

        subtitles = []
        for sub in ctx["subtitleTracks"]:
            lang_slug = re.sub(r"[^a-zA-Z0-9_-]+", "", sub.get("language") or "und") or "und"
            dl_sub = {
                "index": sub["index"],
                "language": sub["language"],
                "displayTitle": sub["displayTitle"],
                "codec": sub["codec"],
                "isDefault": sub["isDefault"],
                "isForced": sub["isForced"],
                "isExternal": bool(sub.get("isExternal")),
                "format": "vtt",
                "fileName": f"sub_{sub['index']}_{lang_slug}.vtt",
                "downloadUrl": sub["deliveryUrl"],
            }
            if sub.get("revision"):
                dl_sub["revision"] = sub["revision"]
            subtitles.append(dl_sub)

        runtime_ticks = max(0, _safe_int(ms.get("RunTimeTicks")) or _safe_int(item.get("RunTimeTicks")) or 0)
        try:
            transcode_avail = bool(f_trans.result())
        except Exception:
            transcode_avail = False
        try:
            lan_ctx = f_lan.result()
        except Exception:
            lan_ctx = None

        est_1080 = _estimate_transcode_size_bytes(runtime_ticks, 4_200_000)
        est_720 = _estimate_transcode_size_bytes(runtime_ticks, 2_100_000)
        download_profiles = [
            {
                "id": "original",
                "label": "Original",
                "estimatedBytes": size_bytes if size_bytes > 0 else None,
                "available": True,
            },
            {
                "id": "1080p",
                "label": "1080p Smaller",
                "estimatedBytes": est_1080,
                "available": transcode_avail,
            },
            {
                "id": "720p",
                "label": "720p Compact",
                "estimatedBytes": est_720,
                "available": transcode_avail,
            },
        ]

        return 200, {
            "jellyfinItemId": item_id,
            "mediaSourceId": ctx["mediaSourceId"],
            "mediaSources": summarize_media_sources(media_sources),
            "title": ctx["title"],
            "subtitle": ctx["subtitle"],
            "mediaType": ctx["mediaType"],
            "tmdbId": ctx["tmdbId"],
            "seriesId": ctx["seriesId"],
            "seasonNumber": ctx["seasonNumber"],
            "episodeNumber": ctx["episodeNumber"],
            "runtimeTicks": runtime_ticks,
            "fileName": file_name,
            "sizeBytes": size_bytes,
            "mimeType": mime_type,
            "downloadUrl": download_url,
            **self._lan_media(item_id, ctx["mediaSourceId"], lan_ctx=lan_ctx),
            "posterUrl": ctx["posterUrl"],
            "stillUrl": ctx["stillUrl"],
            "subtitles": subtitles,
            "transcodeAvailable": transcode_avail,
            "downloadProfiles": download_profiles,
        }

    # ------------------------------------------------------------------ Upstream URL builders for proxy

    def _build_static_video_stream_url(self, norm_id, query_str=""):
        base = self._jellyfin_url_fn().rstrip("/")
        clean_q = sanitize_upstream_query(query_str)
        params = urllib.parse.parse_qsl(clean_q, keep_blank_values=False)
        filtered = [(k, v) for k, v in params if k.lower() != "static"]
        filtered.append(("static", "true"))
        return f"{base}/Videos/{norm_id}/stream?{urllib.parse.urlencode(filtered)}"

    def build_stream_upstream_url(self, item_id, subpath, query_str=""):
        norm_id = normalize_jf_id(item_id)
        if not norm_id:
            return None
        clean_sub = (subpath or "").lstrip("/")
        if not clean_sub:
            return None
        if clean_sub == "direct":
            return self._build_static_video_stream_url(norm_id, query_str)
        base = self._jellyfin_url_fn().rstrip("/")
        clean_q = sanitize_upstream_query(query_str)
        url = f"{base}/videos/{norm_id}/{clean_sub}"
        if clean_q:
            url = f"{url}?{clean_q}"
        return url

    def build_download_upstream_url(self, item_id, query_str=""):
        norm_id = normalize_jf_id(item_id)
        if not norm_id:
            return None
        return self._build_static_video_stream_url(norm_id, query_str)

    def build_subtitle_upstream_url(self, item_id, media_source_id, index_raw, ext_raw):
        norm_id = normalize_jf_id(item_id)
        if not norm_id:
            return None
        ms_id = normalize_media_source_id(media_source_id)
        if not ms_id:
            return None
        idx = _safe_int(index_raw)
        if idx is None or idx < 0:
            return None
        ext = str(ext_raw or "").strip().lower()
        if ext not in ("vtt", "srt"):
            return None
        base = self._jellyfin_url_fn().rstrip("/")
        return f"{base}/Videos/{norm_id}/{ms_id}/Subtitles/{idx}/0/Stream.{ext}"

    def build_trickplay_upstream_url(self, item_id, width_raw, tile_index_raw, media_source_id=None):
        norm_id = normalize_jf_id(item_id)
        if not norm_id:
            return None
        width = _safe_int(width_raw)
        if width is None or width <= 0 or width > 4096:
            return None
        tile_idx = _safe_int(tile_index_raw)
        if tile_idx is None or tile_idx < 0 or tile_idx > 100_000:
            return None
        base = self._jellyfin_url_fn().rstrip("/")
        url = f"{base}/Videos/{norm_id}/Trickplay/{width}/{tile_idx}.jpg"
        if media_source_id is not None:
            ms_id = str(media_source_id).strip()
            if ms_id:
                if not JELLYFIN_MEDIA_SOURCE_ID_RE.match(ms_id):
                    return None
                url = f"{url}?{urllib.parse.urlencode({'mediaSourceId': ms_id})}"
        return url
