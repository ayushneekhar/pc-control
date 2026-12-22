"""NVENC offline transcoder proxy endpoints for Watch."""

import json
import time
import urllib.error

import http_pool as _http_pool

from .constants import TRANSCODE_JOB_ID_RE
from .helpers import _clip, normalize_jf_id


class TranscoderMixin:
    """Proxy helpers for the local NVENC offline transcoder service."""

    _TRANSCODE_JOB_ID_RE = TRANSCODE_JOB_ID_RE

    def _transcoder_base_url(self):
        return str(self._transcoder_url_fn() or "http://127.0.0.1:8925").strip().rstrip("/")

    def get_user_access_token(self, force_refresh=False):
        """Return a cached/minted Jellyfin user access token for local service calls (e.g. transcoder)."""
        uid = self._jf_user_id(timeout=5)
        user_name = self._jf_user_name()
        rec = self._get_or_mint_syncplay_token(
            uid=uid,
            user_name=user_name,
            device_id="pc-control-transcoder",
            device_name="PC Control Server",
            force_refresh=force_refresh,
        )
        return str(rec["accessToken"])

    def is_transcoder_available(self, force_refresh=False):
        now = time.monotonic()
        with self._lock:
            ts, cached = self._transcoder_health_cache
            if not force_refresh and (now - ts) < 30.0:
                return bool(cached)
        base = self._transcoder_base_url()
        ok = False
        try:
            data = _http_pool.request_json("GET", f"{base}/api/health", timeout=1.5)
            ok = isinstance(data, dict) and bool(data.get("ok"))
        except Exception:
            ok = False
        with self._lock:
            self._transcoder_health_cache = (now, ok)
        return ok

    def transcoder_health(self):
        """GET /pc/api/watch/transcode/health"""
        base = self._transcoder_base_url()
        try:
            data = _http_pool.request_json("GET", f"{base}/api/health", timeout=3)
            if isinstance(data, dict):
                out = dict(data)
                out.setdefault("available", bool(data.get("ok")))
                with self._lock:
                    self._transcoder_health_cache = (time.monotonic(), bool(data.get("ok")))
                return 200, out
            return 502, {"ok": False, "available": False, "error": "Invalid transcoder response"}
        except Exception as e:
            with self._lock:
                self._transcoder_health_cache = (time.monotonic(), False)
            return 503, {"ok": False, "available": False, "error": _clip(f"Transcoder unavailable: {e}", 200)}

    def _transcoder_request(self, method, path, body=None, timeout=15):
        base = self._transcoder_base_url()
        url = f"{base}{path}"
        data = json.dumps(body).encode("utf-8") if body is not None else None
        for attempt in range(2):
            token = self.get_user_access_token(force_refresh=(attempt > 0))
            headers = {
                "Accept": "application/json",
                "X-Emby-Token": token,
            }
            if data is not None:
                headers["Content-Type"] = "application/json"
            try:
                return 200, _http_pool.request_json(method, url, headers=headers, body=data, timeout=timeout)
            except urllib.error.HTTPError as e:
                if e.code == 401 and attempt == 0:
                    continue
                err_msg = f"Transcoder HTTP {e.code}"
                try:
                    raw = e.read(4096)
                    parsed = json.loads(raw.decode("utf-8", "replace"))
                    if isinstance(parsed, dict) and parsed.get("error"):
                        err_msg = str(parsed["error"])
                except Exception:
                    pass
                return e.code, {"error": _clip(err_msg, 240)}
        return 401, {"error": "Transcoder authentication failed"}

    @staticmethod
    def _decorate_transcode_job(job):
        if not isinstance(job, dict):
            return job
        out = dict(job)
        jid = str(out.get("id") or "").strip()
        if jid:
            out["downloadUrl"] = f"/pc/api/watch/transcode/{jid}/file"
        return out

    def transcoder_start_job(self, body):
        """POST /pc/api/watch/transcode (Tailscale-only)"""
        if not isinstance(body, dict):
            return 400, {"error": "JSON object required"}
        profile = str(body.get("profile") or "").strip().lower()
        if profile not in ("1080p", "720p"):
            return 400, {"error": "profile must be '1080p' or '720p'"}
        raw_item_id = body.get("jellyfinItemId") or body.get("itemId")
        item_id = normalize_jf_id(raw_item_id)
        if not item_id:
            try:
                uid = self._jf_user_id(timeout=5)
                item_id = self._resolve_playable_item_id(
                    uid,
                    jellyfin_item_id=raw_item_id,
                    tmdb_id=body.get("tmdbId"),
                    media_type=body.get("mediaType"),
                    season=body.get("season") if body.get("season") is not None else body.get("seasonNumber"),
                    episode=body.get("episode") if body.get("episode") is not None else body.get("episodeNumber"),
                )
            except (OSError, ValueError) as e:
                return 502, {"error": _clip(f"Jellyfin lookup failed: {e}", 240)}
        if not item_id:
            return 404, {"error": "Playable item not found in Jellyfin library"}
        try:
            code, res = self._transcoder_request(
                "POST",
                "/api/transcode",
                body={"itemId": item_id, "profile": profile},
                timeout=15,
            )
            if code == 200 and isinstance(res, dict):
                return 200, self._decorate_transcode_job(res)
            return code, res if isinstance(res, dict) else {"error": "Transcoder failed"}
        except (OSError, ValueError) as e:
            return 503, {"error": _clip(f"Transcoder unreachable: {e}", 240)}

    def transcoder_list_jobs(self):
        """GET /pc/api/watch/transcode (Tailscale-only)"""
        try:
            code, res = self._transcoder_request("GET", "/api/transcode", timeout=10)
            if code == 200 and isinstance(res, dict):
                out = dict(res)
                if isinstance(out.get("jobs"), list):
                    out["jobs"] = [self._decorate_transcode_job(j) for j in out["jobs"]]
                return 200, out
            return code, res if isinstance(res, dict) else {"error": "Transcoder failed"}
        except (OSError, ValueError) as e:
            return 503, {"error": _clip(f"Transcoder unreachable: {e}", 240)}

    def transcoder_get_job(self, job_id):
        """GET /pc/api/watch/transcode/<jobId> (Tailscale-only)"""
        jid = str(job_id or "").strip()
        if not self._TRANSCODE_JOB_ID_RE.match(jid):
            return 400, {"error": "Invalid transcode job id"}
        try:
            code, res = self._transcoder_request("GET", f"/api/transcode/{jid}", timeout=10)
            if code == 200 and isinstance(res, dict):
                return 200, self._decorate_transcode_job(res)
            return code, res if isinstance(res, dict) else {"error": "Transcoder failed"}
        except (OSError, ValueError) as e:
            return 503, {"error": _clip(f"Transcoder unreachable: {e}", 240)}

    def transcoder_delete_job(self, job_id):
        """DELETE /pc/api/watch/transcode/<jobId> (Tailscale-only)"""
        jid = str(job_id or "").strip()
        if not self._TRANSCODE_JOB_ID_RE.match(jid):
            return 400, {"error": "Invalid transcode job id"}
        try:
            return self._transcoder_request("DELETE", f"/api/transcode/{jid}", timeout=10)
        except (OSError, ValueError) as e:
            return 503, {"error": _clip(f"Transcoder unreachable: {e}", 240)}

    def build_transcode_file_upstream_url(self, job_id):
        jid = str(job_id or "").strip()
        if not self._TRANSCODE_JOB_ID_RE.match(jid):
            return None
        return f"{self._transcoder_base_url()}/api/transcode/{jid}/file"
