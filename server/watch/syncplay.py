"""SyncPlay session auth bootstrap, QuickConnect token store, group discovery, and voice presence."""

import json
import os
import re
import tempfile
import threading
import time
import urllib.error
import urllib.parse

import http_pool as _http_pool

from .constants import (
    PLAYER_CLIENT_NAME,
    PLAYER_CLIENT_VERSION,
    SYNCPLAY_DEVICE_ID_RE,
    SYNCPLAY_OBSERVER_DEVICE_ID,
    SYNCPLAY_TOKEN_MEM_TTL_SEC,
)
from .helpers import (
    _SUBTASK_EXECUTOR,
    _clip,
    _format_episode_label,
    _safe_int,
    _submit_ctx,
    normalize_jf_id,
)


class SyncPlayMixin:
    """SyncPlay QuickConnect token lifecycle, group discovery, and Watch Together voice rooms."""

    @staticmethod
    def _sanitize_auth_token_field(value, default, limit=80):
        cleaned = re.sub(r'["\r\n\\]+', " ", str(value or "")).strip()
        cleaned = re.sub(r"\s+", " ", cleaned)
        return (cleaned[:limit] or default)

    def _syncplay_auth_header(self, device_id, device_name, token=None):
        safe_dev_name = self._sanitize_auth_token_field(device_name, "Android", 64)
        safe_dev_id = self._sanitize_auth_token_field(device_id, "pc-control-android", 96)
        parts = [
            f'Client="{PLAYER_CLIENT_NAME}"',
            f'Device="{safe_dev_name}"',
            f'DeviceId="{safe_dev_id}"',
            f'Version="{PLAYER_CLIENT_VERSION}"',
        ]
        if token:
            safe_tok = self._sanitize_auth_token_field(token, "", 256)
            if safe_tok:
                parts.append(f'Token="{safe_tok}"')
        return "MediaBrowser " + ", ".join(parts)

    def _jf_user_request(self, method, path, auth_header, body=None, timeout=8):
        base = self._jellyfin_url_fn().rstrip("/")
        headers = {"Authorization": auth_header, "Accept": "application/json"}
        data = None
        if body is not None:
            data = json.dumps(body, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json"
        elif method in ("POST", "PUT"):
            data = b""
        return _http_pool.request_json(method, f"{base}{path}", headers=headers, body=data, timeout=timeout)

    def _syncplay_store_sig(self):
        try:
            st = os.stat(self._syncplay_store_path)
            return (st.st_mtime_ns, st.st_size)
        except OSError:
            return None

    def _load_syncplay_store_locked(self):
        try:
            with open(self._syncplay_store_path, "r", encoding="utf-8") as f:
                data = json.load(f)
            return data if isinstance(data, dict) else {}
        except (FileNotFoundError, ValueError, OSError):
            return {}

    def _save_syncplay_store_locked(self, data):
        path = self._syncplay_store_path
        parent = os.path.dirname(path)
        if parent:
            os.makedirs(parent, exist_ok=True)
        fd, tmp = tempfile.mkstemp(prefix=".syncplay-", suffix=".tmp", dir=parent or ".")
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as f:
                json.dump(data, f, indent=2)
            os.chmod(tmp, 0o600)
            os.replace(tmp, path)
        except Exception:
            try:
                os.unlink(tmp)
            except OSError:
                pass
            raise

    def _get_syncplay_key_lock(self, store_key):
        with self._syncplay_lock:
            lock = self._syncplay_key_locks.get(store_key)
            if lock is None:
                lock = threading.Lock()
                self._syncplay_key_locks[store_key] = lock
            return lock

    def _get_or_mint_syncplay_token(self, uid, user_name, device_id, device_name, force_refresh=False):
        base = self._jellyfin_url_fn().rstrip("/")
        store_key = f"{base}|{uid}|{device_id}"

        # Fast path: short-TTL in-memory validated token avoids disk read + /Users/Me round-trip on hot paths
        if not force_refresh:
            file_sig = self._syncplay_store_sig()
            now_mono = time.monotonic()
            with self._syncplay_lock:
                mem = self._syncplay_mem_cache.get(store_key)
                if mem is not None:
                    exp_mono, cached_sig, rec = mem
                    if now_mono < exp_mono and cached_sig == file_sig:
                        return {**rec, "deviceName": device_name}

        # Serialize per (base, uid, device_id) without holding global _syncplay_lock across network I/O
        key_lock = self._get_syncplay_key_lock(store_key)
        with key_lock:
            if not force_refresh:
                file_sig = self._syncplay_store_sig()
                now_mono = time.monotonic()
                with self._syncplay_lock:
                    mem = self._syncplay_mem_cache.get(store_key)
                    if mem is not None:
                        exp_mono, cached_sig, rec = mem
                        if now_mono < exp_mono and cached_sig == file_sig:
                            return {**rec, "deviceName": device_name}
                    store = self._load_syncplay_store_locked()
                    cached = store.get(store_key)
                if isinstance(cached, dict) and cached.get("accessToken"):
                    tok = str(cached["accessToken"]).strip()
                    if tok:
                        auth_hdr = self._syncplay_auth_header(device_id, device_name, token=tok)
                        try:
                            me = self._jf_user_request("GET", "/Users/Me", auth_hdr, timeout=5)
                            if isinstance(me, dict) and str(me.get("Id") or "").replace("-", "").lower() == uid.replace("-", "").lower():
                                record = {
                                    "accessToken": tok,
                                    "userId": uid,
                                    "userName": str(me.get("Name") or user_name or "ayush").strip(),
                                    "deviceId": device_id,
                                    "deviceName": device_name,
                                }
                                with self._syncplay_lock:
                                    self._syncplay_mem_cache[store_key] = (
                                        time.monotonic() + SYNCPLAY_TOKEN_MEM_TTL_SEC,
                                        self._syncplay_store_sig(),
                                        record,
                                    )
                                return dict(record)
                        except Exception:
                            pass
            else:
                with self._syncplay_lock:
                    self._syncplay_mem_cache.pop(store_key, None)

            # Mint a real user-scoped access token via Jellyfin QuickConnect + admin Authorize
            client_auth = self._syncplay_auth_header(device_id, device_name, token=None)
            init_res = self._jf_user_request("POST", "/QuickConnect/Initiate", client_auth, timeout=8)
            code = str((init_res or {}).get("Code") or "").strip()
            secret = str((init_res or {}).get("Secret") or "").strip()
            if not code or not secret:
                raise ValueError("Jellyfin QuickConnect initiation failed (is QuickConnect enabled?)")

            qs = urllib.parse.urlencode({"code": code, "userId": uid})
            self._jf_request("POST", f"/QuickConnect/Authorize?{qs}", body=None, timeout=8)

            auth_res = self._jf_user_request(
                "POST",
                "/Users/AuthenticateWithQuickConnect",
                client_auth,
                body={"Secret": secret},
                timeout=8,
            )
            access_token = str((auth_res or {}).get("AccessToken") or "").strip()
            if not access_token:
                raise ValueError("Jellyfin QuickConnect authentication returned no AccessToken")
            user_obj = (auth_res or {}).get("User") if isinstance((auth_res or {}).get("User"), dict) else {}
            resolved_name = str(user_obj.get("Name") or user_name or "ayush").strip()

            record = {
                "accessToken": access_token,
                "userId": uid,
                "userName": resolved_name,
                "deviceId": device_id,
                "deviceName": device_name,
                "mintedAt": int(time.time()),
            }
            with self._syncplay_lock:
                store = self._load_syncplay_store_locked()
                store[store_key] = record
                try:
                    self._save_syncplay_store_locked(store)
                except OSError:
                    pass
                self._syncplay_mem_cache[store_key] = (
                    time.monotonic() + SYNCPLAY_TOKEN_MEM_TTL_SEC,
                    self._syncplay_store_sig(),
                    record,
                )
            return dict(record)

    @staticmethod
    def _derive_voice_signaling_url(pub_url):
        override = str(os.environ.get("WATCH_TOGETHER_VOICE_URL") or "").strip()
        if override:
            return override
        raw = str(pub_url or "").strip()
        if not raw:
            return ""
        parsed = urllib.parse.urlsplit(raw)
        host = parsed.hostname
        if not host:
            return ""
        scheme = "wss" if parsed.scheme.lower() == "https" else "ws"
        host_part = f"[{host}]" if ":" in host else host
        return f"{scheme}://{host_part}:8925/api/voice/ws"

    @staticmethod
    def _is_projector_session(device_name, client):
        combined = f"{device_name or ''} {client or ''}".strip().lower()
        if not combined:
            return False
        return ("lumio" in combined) or ("projector" in combined)

    @staticmethod
    def _is_internal_observer_session(session):
        if not isinstance(session, dict):
            return True
        dev_id = str(session.get("DeviceId") or "").strip().lower()
        if dev_id in (SYNCPLAY_OBSERVER_DEVICE_ID.lower(), "pc-control-transcoder"):
            return True
        dev_name = str(session.get("DeviceName") or "").strip().lower()
        if dev_name in ("pc control observer", "pc control server"):
            return True
        return False

    def _fetch_voice_rooms(self, timeout=1.5):
        url = str(os.environ.get("WATCH_TOGETHER_VOICE_ROOMS_URL") or "").strip()
        if not url:
            url = f"{self._transcoder_base_url()}/api/voice/rooms"
        try:
            data = _http_pool.request_json("GET", url, timeout=timeout)
        except Exception:
            return {}
        if not isinstance(data, dict):
            return {}
        raw_rooms = data.get("rooms")
        if not isinstance(raw_rooms, dict):
            return {}
        out = {}
        for room_id, raw_peers in raw_rooms.items():
            rid = str(room_id or "").strip()
            if not rid or not isinstance(raw_peers, list):
                continue
            cleaned_peers = []
            for peer in raw_peers:
                if not isinstance(peer, dict):
                    continue
                pid = str(peer.get("peerId") or "").strip()
                if not pid:
                    continue
                cleaned_peers.append({
                    "peerId": pid,
                    "userId": str(peer.get("userId") or "").strip(),
                    "userName": _clip(peer.get("userName") or "", 80),
                    "deviceName": _clip(peer.get("deviceName") or "", 100),
                    "muted": bool(peer.get("muted", False)),
                    "speaking": bool(peer.get("speaking", False)),
                    "joinedAt": peer.get("joinedAt"),
                })
            out[rid] = cleaned_peers
        return out

    def syncplay_session(self, body):
        """POST /pc/api/watch/syncplay/session (Tailscale-only) — bootstrap user Jellyfin session for SyncPlay."""
        if not isinstance(body, dict):
            return 400, {"error": "JSON object required"}

        raw_dev_id = str(body.get("deviceId") or "pc-control-android").strip()
        if not SYNCPLAY_DEVICE_ID_RE.match(raw_dev_id):
            return 400, {"error": "Invalid deviceId"}
        device_name = self._sanitize_auth_token_field(body.get("deviceName"), "PC Control", 64)
        force_refresh = bool(body.get("forceRefresh", False))

        try:
            uid = self._jf_user_id(timeout=5)
            user_name = self._jf_user_name()
            rec = self._get_or_mint_syncplay_token(
                uid=uid,
                user_name=user_name,
                device_id=raw_dev_id,
                device_name=device_name,
                force_refresh=force_refresh,
            )
        except urllib.error.HTTPError as e:
            return 502, {"error": f"Jellyfin SyncPlay auth failed: HTTP {e.code}"}
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin SyncPlay auth failed: {e}", 240)}

        pub_url = str(self._jellyfin_public_url_fn() or "").strip().rstrip("/")
        if not pub_url:
            pub_url = self._jellyfin_url_fn().rstrip("/")

        return 200, {
            "jellyfinUrl": pub_url,
            "voiceSignalingUrl": self._derive_voice_signaling_url(pub_url),
            "accessToken": rec["accessToken"],
            "userId": rec["userId"],
            "userName": rec["userName"],
            "deviceId": rec["deviceId"],
            "deviceName": rec["deviceName"],
        }

    def syncplay_groups(self):
        """GET /pc/api/watch/syncplay/groups — list open Jellyfin SyncPlay groups enriched with playing item, device, and voice peer metadata."""
        try:
            uid = self._jf_user_id(timeout=5)
            user_name = self._jf_user_name()
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin user lookup failed: {e}", 240)}

        raw_groups = None
        for attempt in range(2):
            try:
                rec = self._get_or_mint_syncplay_token(
                    uid=uid,
                    user_name=user_name,
                    device_id=SYNCPLAY_OBSERVER_DEVICE_ID,
                    device_name="PC Control Observer",
                    force_refresh=(attempt > 0),
                )
                auth_hdr = self._syncplay_auth_header(
                    SYNCPLAY_OBSERVER_DEVICE_ID,
                    "PC Control Observer",
                    token=rec["accessToken"],
                )
                raw_groups = self._jf_user_request("GET", "/SyncPlay/List", auth_hdr, timeout=6)
                break
            except urllib.error.HTTPError as e:
                if e.code == 401 and attempt == 0:
                    continue
                return 502, {"error": f"Jellyfin SyncPlay list failed: HTTP {e.code}"}
            except (OSError, ValueError) as e:
                return 502, {"error": _clip(f"Jellyfin SyncPlay list failed: {e}", 240)}

        if not isinstance(raw_groups, list):
            raw_groups = []

        # Enrich open groups with active /Sessions metadata and Watch Together voice presence concurrently (best-effort)
        playing_by_user = {}
        sessions_by_user = {}
        voice_rooms = {}
        if raw_groups:
            def _load_sessions():
                try:
                    res = self._jf_get("/Sessions", timeout=5)
                    return res if isinstance(res, list) else []
                except Exception:
                    return []

            fut_sessions = _submit_ctx(_SUBTASK_EXECUTOR, _load_sessions)
            fut_voice = _submit_ctx(_SUBTASK_EXECUTOR, self._fetch_voice_rooms, 1.5)
            sessions = fut_sessions.result()
            voice_rooms = fut_voice.result()

            for s in sessions:
                if not isinstance(s, dict) or self._is_internal_observer_session(s):
                    continue
                uname = str(s.get("UserName") or "").strip().lower()
                if not uname:
                    continue
                sessions_by_user.setdefault(uname, []).append(s)
                npi = s.get("NowPlayingItem")
                if isinstance(npi, dict) and npi.get("Id"):
                    # Prefer the most recent active playing session per user
                    if uname not in playing_by_user:
                        playing_by_user[uname] = (npi, s.get("PlayState") or {})

        current_user_names = {
            str(user_name or "").strip().lower(),
            str(self._preferred_user_fn() or "").strip().lower(),
        }
        current_user_names.discard("")

        groups = []
        for g in raw_groups:
            if not isinstance(g, dict):
                continue
            gid = str(g.get("GroupId") or "").strip()
            if not gid:
                continue
            participants = [
                str(p).strip()
                for p in (g.get("Participants") if isinstance(g.get("Participants"), list) else [])
                if p and str(p).strip()
            ]
            includes_current_user = any(p.lower() in current_user_names for p in participants)

            matched_npi = None
            matched_ps = None
            for p in participants:
                hit = playing_by_user.get(p.lower())
                if hit is not None:
                    matched_npi, matched_ps = hit
                    break

            np_item_id = None
            np_series_id = None
            np_title = None
            np_ep_label = None
            np_media_type = None
            np_pos_ticks = None
            if isinstance(matched_npi, dict):
                np_item_id = normalize_jf_id(matched_npi.get("Id"))
                itype = str(matched_npi.get("Type") or "")
                if itype == "Episode":
                    np_media_type = "episode"
                    np_series_id = normalize_jf_id(matched_npi.get("SeriesId"))
                    np_title = _clip(matched_npi.get("SeriesName") or matched_npi.get("Name") or "", 160) or None
                    sn = _safe_int(matched_npi.get("ParentIndexNumber"))
                    en = _safe_int(matched_npi.get("IndexNumber"))
                    ep_name = _clip(matched_npi.get("Name") or "", 100)
                    np_ep_label = _format_episode_label(sn, en, ep_name or None)
                else:
                    np_media_type = "movie"
                    np_title = _clip(matched_npi.get("Name") or "", 160) or None
                if isinstance(matched_ps, dict):
                    np_pos_ticks = _safe_int(matched_ps.get("PositionTicks"))

            participant_devices = []
            seen_device_keys = set()
            for p in participants:
                p_low = p.lower()
                user_sessions = sessions_by_user.get(p_low, [])
                if not user_sessions:
                    continue
                # Prefer sessions playing the matched item, then any playing session, then active/all sessions
                same_item_sessions = [
                    s for s in user_sessions
                    if np_item_id
                    and isinstance(s.get("NowPlayingItem"), dict)
                    and normalize_jf_id(s["NowPlayingItem"].get("Id")) == np_item_id
                ]
                playing_sessions = [
                    s for s in user_sessions
                    if isinstance(s.get("NowPlayingItem"), dict) and s["NowPlayingItem"].get("Id")
                ]
                chosen_sessions = same_item_sessions or playing_sessions or user_sessions
                for s in chosen_sessions:
                    sid = str(s.get("Id") or "").strip()
                    dev_name = _clip(s.get("DeviceName") or "", 100)
                    client_name = _clip(s.get("Client") or "", 80)
                    dedup_key = (p_low, sid or f"{dev_name.lower()}|{client_name.lower()}")
                    if dedup_key in seen_device_keys:
                        continue
                    seen_device_keys.add(dedup_key)
                    participant_devices.append({
                        "userName": str(s.get("UserName") or p).strip(),
                        "deviceName": dev_name,
                        "client": client_name,
                        "sessionId": sid,
                        "isProjector": self._is_projector_session(dev_name, client_name),
                    })

            groups.append({
                "groupId": gid,
                "groupName": _clip(g.get("GroupName") or "SyncPlay group", 120),
                "state": str(g.get("State") or "Idle"),
                "participants": participants,
                "includesCurrentUser": includes_current_user,
                "participantDevices": participant_devices,
                "voicePeers": voice_rooms.get(gid, []),
                "lastUpdatedAt": str(g.get("LastUpdatedAt") or ""),
                "nowPlayingItemId": np_item_id,
                "nowPlayingSeriesId": np_series_id,
                "nowPlayingTitle": np_title,
                "nowPlayingEpisodeLabel": np_ep_label,
                "nowPlayingMediaType": np_media_type,
                "nowPlayingPositionTicks": np_pos_ticks,
            })

        return 200, {"groups": groups}
