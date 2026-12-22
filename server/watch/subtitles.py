"""Subtitle search, download, backup cleanup, and active Jellyfin session push."""

import os
import re
import time
import urllib.error
import urllib.parse

import subsync as _subsync_mod

from .constants import PLAYER_DEVICE_ID
from .helpers import (
    _SUBTASK_EXECUTOR,
    _clip,
    _safe_int,
    _submit_ctx,
    _vote_avg,
    normalize_jf_id,
    normalize_media_source_id,
)

_select_media_source = _subsync_mod.select_media_source
_get_media_streams = _subsync_mod.get_media_streams


class SubtitlesMixin:
    """Remote subtitle search, download, refresh waiting, and active-session subtitle push."""

    def search_subtitles(self, jellyfin_item_id_raw, language_raw="eng"):
        """GET /pc/api/watch/subtitles/search?jellyfinItemId=<id>&language=eng"""
        item_id = normalize_jf_id(jellyfin_item_id_raw)
        if not item_id:
            return 400, {"error": "Valid jellyfinItemId is required"}
        lang = str(language_raw or "eng").strip().lower()
        if not re.fullmatch(r"[a-z]{2,3}", lang):
            lang = "eng"

        f_search = _submit_ctx(
            _SUBTASK_EXECUTOR,
            self._jf_get,
            f"/Items/{item_id}/RemoteSearch/Subtitles/{lang}",
            15,
        )
        f_meta = _submit_ctx(_SUBTASK_EXECUTOR, self.get_tv_item_metadata, item_id, None, None, True)

        try:
            raw_results = f_search.result()
        except urllib.error.HTTPError as e:
            if e.code == 404:
                return 404, {"error": "Jellyfin item not found"}
            return 502, {"error": f"Jellyfin subtitle search failed: HTTP {e.code}"}
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin subtitle search failed: {e}", 240)}

        results = []
        for entry in raw_results if isinstance(raw_results, list) else []:
            if not isinstance(entry, dict):
                continue
            sid = str(entry.get("Id") or "").strip()
            if not sid:
                continue
            raw_hi = entry.get("IsHearingImpaired")
            is_hi = bool(raw_hi) if isinstance(raw_hi, bool) else None
            results.append({
                "id": sid,
                "name": _clip(entry.get("Name") or "Subtitle", 180),
                "format": str(entry.get("Format") or "").strip().lower(),
                "language": str(entry.get("ThreeLetterISOLanguageName") or entry.get("Language") or lang).strip().lower(),
                "downloadCount": _safe_int(entry.get("DownloadCount")),
                "communityRating": _vote_avg(entry.get("CommunityRating")),
                "isHashMatch": bool(entry.get("IsHashMatch")),
                "isHearingImpaired": is_hi,
                "providerName": _clip(entry.get("ProviderName") or "", 60),
            })

        results.sort(
            key=lambda s: (
                0 if s["isHashMatch"] else 1,
                -(s["downloadCount"] or 0),
                -(s["communityRating"] or 0.0),
                s["name"].lower(),
            )
        )
        media_file_name = None
        try:
            meta = f_meta.result()
            media_file_name = meta.get("fileName") if isinstance(meta, dict) else None
        except Exception:
            media_file_name = None

        return 200, {
            "jellyfinItemId": item_id,
            "language": lang,
            "mediaFileName": media_file_name,
            "results": results[:25],
        }

    def download_subtitle(self, body):
        """POST /pc/api/watch/subtitles/download"""
        if not isinstance(body, dict):
            return 400, {"error": "JSON object required"}
        item_id = normalize_jf_id(body.get("jellyfinItemId"))
        if not item_id:
            return 400, {"error": "Valid jellyfinItemId is required"}
        sub_id = str(body.get("subtitleId") or "").strip()
        if not sub_id or len(sub_id) > 512:
            return 400, {"error": "Valid subtitleId is required"}
        req_ms_id = normalize_media_source_id(body.get("mediaSourceId"))

        try:
            uid = self._jf_user_id(timeout=5)
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin user lookup failed: {e}", 240)}

        def _stat_sub(path_str):
            if not path_str:
                return None, None
            try:
                st = os.stat(path_str)
                return int(st.st_mtime_ns), int(st.st_size)
            except OSError:
                return None, None

        def _subtitle_snapshot(it):
            if not isinstance(it, dict):
                return set(), {}
            streams = _get_media_streams(it, media_source_id=req_ms_id)
            indices = set()
            ext_sigs = {}
            for st in streams:
                if isinstance(st, dict) and str(st.get("Type") or "") == "Subtitle":
                    idx = _safe_int(st.get("Index"))
                    if idx is not None:
                        indices.add(idx)
                        if bool(st.get("IsExternal")):
                            p = str(st.get("Path") or "").strip()
                            mtime_ns, size = _stat_sub(p)
                            ext_sigs[idx] = (p, mtime_ns, size)
            return indices, ext_sigs

        def _find_overwritten_externals(cur_ext_sigs, before_ext_sigs):
            changed = []
            for idx, (p, mtime_ns, size) in cur_ext_sigs.items():
                prev = before_ext_sigs.get(idx)
                if prev is None:
                    continue
                prev_p, prev_mtime, prev_size = prev
                if p != prev_p:
                    changed.append((mtime_ns or 0, idx, p))
                elif (mtime_ns is not None or size is not None) and (mtime_ns != prev_mtime or size != prev_size):
                    changed.append((mtime_ns or 0, idx, p))
            changed.sort(key=lambda item: item[0], reverse=True)
            return changed

        prev_indices = set()
        prev_ext_sigs = {}
        try:
            before_item = self._jf_get(
                f"/Users/{uid}/Items/{item_id}?{urllib.parse.urlencode({'Fields': 'MediaSources,MediaStreams,Path'})}",
                timeout=5,
            )
            prev_indices, prev_ext_sigs = _subtitle_snapshot(before_item)
        except Exception:
            prev_indices = set()
            prev_ext_sigs = {}

        quoted_sub = urllib.parse.quote(sub_id, safe="")
        try:
            self._jf_request(
                "POST",
                f"/Items/{item_id}/RemoteSearch/Subtitles/{quoted_sub}",
                body=None,
                timeout=15,
                include_client_meta=True,
            )
        except urllib.error.HTTPError as e:
            if e.code == 404:
                return 404, {"error": "Subtitle or Jellyfin item not found"}
            return 502, {"error": f"Jellyfin subtitle download failed: HTTP {e.code}"}
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin subtitle download failed: {e}", 240)}

        def _download_detected(it):
            cur_indices, cur_ext_sigs = _subtitle_snapshot(it)
            if prev_indices:
                if cur_indices - prev_indices:
                    return True
                if _find_overwritten_externals(cur_ext_sigs, prev_ext_sigs):
                    return True
                return False
            return bool(cur_indices)

        # Refresh item metadata on Jellyfin and wait for the new or overwritten external subtitle stream
        # (wakes immediately on ItemUpdated webhook / LibraryChanged WebSocket event).
        fields = "MediaSources,MediaStreams,Path,Overview,ProviderIds,ImageTags,ParentBackdropItemId,SeriesId"
        item = self.refresh_item_and_wait(
            item_id,
            uid=uid,
            predicate=_download_detected,
            timeout=6.0,
            fields=fields,
        )

        subtitle_tracks = []
        added_track_index = None
        changed_sub_path = None
        if isinstance(item, dict) and item.get("Id"):
            ms = _select_media_source(item, media_source_id=req_ms_id)
            ctx = self._extract_item_media_context(uid, item, ms)
            subtitle_tracks = ctx["subtitleTracks"]
            _, cur_ext_sigs = _subtitle_snapshot(item)
            new_tracks = [t for t in subtitle_tracks if t.get("index") not in prev_indices]
            ext_new = [t for t in new_tracks if t.get("isExternal")]
            chosen = (ext_new[0] if ext_new else (new_tracks[0] if new_tracks else None))
            if chosen is not None:
                added_track_index = chosen.get("index")
                if added_track_index in cur_ext_sigs:
                    changed_sub_path = cur_ext_sigs[added_track_index][0] or None
            else:
                overwritten = _find_overwritten_externals(cur_ext_sigs, prev_ext_sigs)
                if overwritten:
                    _, ov_idx, ov_path = overwritten[0]
                    added_track_index = ov_idx
                    changed_sub_path = ov_path or None

        # Remove any stale `.orig` backup when a subtitle file is freshly downloaded/overwritten
        version_token = None
        if changed_sub_path:
            orig_path = _subsync_mod.backup_path_for(changed_sub_path)
            if os.path.isfile(orig_path):
                try:
                    with _subsync_mod.path_lock(changed_sub_path):
                        if os.path.isfile(orig_path):
                            os.unlink(orig_path)
                except OSError:
                    pass
            mtime_ns, _ = _stat_sub(changed_sub_path)
            if mtime_ns is not None:
                version_token = str(mtime_ns)

        if version_token is None:
            version_token = str(int(time.time() * 1000))

        self.invalidate_tv_item_metadata(item_id)

        pushed_sessions = self._push_subtitle_to_active_sessions(
            item_id,
            added_track_index,
            reload=True,
            version_token=version_token,
        )

        return 200, {
            "ok": True,
            "jellyfinItemId": item_id,
            "subtitleId": sub_id,
            "addedTrackIndex": added_track_index,
            "subtitleTracks": subtitle_tracks,
            "pushedSessions": pushed_sessions,
        }

    def _push_subtitle_to_active_sessions(self, item_id, stream_index, reload=True, version_token=None):
        """Best-effort push SetSubtitleStreamIndex (with Reload/Version) to active Jellyfin sessions playing item_id."""
        if stream_index is None or isinstance(stream_index, bool):
            return []
        try:
            idx = int(stream_index)
        except (TypeError, ValueError):
            return []
        if idx < 0:
            return []
        target_norm = normalize_jf_id(item_id)
        if not target_norm:
            return []
        target_lower = target_norm.lower()

        try:
            sessions = self._jf_get("/Sessions", timeout=4)
        except Exception:
            return []
        if not isinstance(sessions, list):
            return []

        cmd_args = {"Index": str(idx)}
        if reload:
            cmd_args["Reload"] = "true"
            cmd_args["Version"] = str(version_token if version_token is not None else int(time.time() * 1000))

        pushed = []
        for sess in sessions:
            if not isinstance(sess, dict):
                continue
            sid = str(sess.get("Id") or "").strip()
            if not sid:
                continue
            if str(sess.get("DeviceId") or "").strip() == PLAYER_DEVICE_ID:
                continue
            if sess.get("SupportsRemoteControl") is False:
                continue
            supported_cmds = sess.get("SupportedCommands")
            if not isinstance(supported_cmds, list) or not any(
                isinstance(c, str) and c == "SetSubtitleStreamIndex" for c in supported_cmds
            ):
                continue

            now_item = sess.get("NowPlayingItem")
            if not isinstance(now_item, dict):
                continue
            playing_norm = normalize_jf_id(now_item.get("Id"))
            if not playing_norm or playing_norm.lower() != target_lower:
                continue

            sid_quoted = urllib.parse.quote(sid, safe="")
            try:
                self._jf_request(
                    "POST",
                    f"/Sessions/{sid_quoted}/Command",
                    body={
                        "Name": "SetSubtitleStreamIndex",
                        "Arguments": dict(cmd_args),
                    },
                    timeout=4,
                )
                label = str(sess.get("DeviceName") or sess.get("Client") or sid).strip()
                pushed.append(label)
            except Exception:
                continue
        return pushed
