"""Jellyfin Quick Connect: authorize a waiting Jellyfin client (TV, projector, browser) by code.

Flow: the new client shows a short code (Jellyfin 10.8+ uses 6 digits) after calling
`POST /QuickConnect/Initiate`. The Watch app sends that code here and we call
`POST /QuickConnect/Authorize?code=<code>&userId=<id>` with the server API key
(`Authorization: MediaBrowser Token="..."`; Jellyfin 10.11+/12 rejects `X-Emby-Token`).
The client then finishes sign-in on its own as the signed-in Watch user's Jellyfin account.

Live Jellyfin responses (verified against 127.0.0.1:8096):
- 200 `true`          authorized
- 404                 unknown or expired code
- 500                 code already authorized (Jellyfin throws on a second authorize)
- 401/403             bad API key, or Quick Connect turned off
"""

import json
import re
import urllib.error
import urllib.parse

QUICK_CONNECT_CODE_MAX_LEN = 32
_CODE_SEPARATORS_RE = re.compile(r"[\s\-\u2010-\u2015]+")
_CODE_RE = re.compile(r"^[A-Za-z0-9]+$")

MSG_INVALID_CODE = "That code is invalid or has expired. Get a new code on the device and try again."
MSG_ALREADY_USED = "That code was already used or has expired. Get a new code on the device and try again."
MSG_DISABLED = "Quick Connect is turned off in Jellyfin. Enable it in Dashboard > General > Quick Connect."
MSG_UNREACHABLE = "Jellyfin is unreachable right now. Try again in a moment."
MSG_REJECTED = "Jellyfin rejected the request. Check the server's Jellyfin API key."
MSG_NO_KEY = "The server has no Jellyfin API key configured."
MSG_NO_USER = "Your account isn't linked to a Jellyfin user."


def normalize_quick_connect_code(raw):
    """Strip whitespace and dashes; return the code or None when empty/invalid."""
    if raw is None:
        return None
    if isinstance(raw, int) and not isinstance(raw, bool):
        raw = str(raw)
    if not isinstance(raw, str):
        return None
    code = _CODE_SEPARATORS_RE.sub("", raw)
    if not code or len(code) > QUICK_CONNECT_CODE_MAX_LEN or not _CODE_RE.fullmatch(code):
        return None
    return code


class QuickConnectMixin:
    def _quick_connect_enabled(self, timeout=4):
        """True/False from `GET /QuickConnect/Enabled`, or None when it can't be determined."""
        try:
            res = self._jf_request("GET", "/QuickConnect/Enabled", timeout=timeout)
        except Exception:
            return None
        if isinstance(res, bool):
            return res
        return None

    def _quick_connect_user_id(self):
        """Resolve the active principal's Jellyfin user ID, requiring an exact name match.

        `_jf_user_id` falls back to the first Jellyfin user for playback convenience; for
        authorizing a new device that fallback would sign the device in as someone else.
        """
        pref = self._active_user_key()
        uid = self._jf_user_id()
        name = str(self._jf_user_name(pref) or "").strip().lower()
        if not uid or name != pref:
            return None
        return uid

    def quick_connect_authorize(self, body):
        body = body if isinstance(body, dict) else {}
        code = normalize_quick_connect_code(body.get("code"))
        if code is None:
            return 400, {"ok": False, "error": "Enter the code shown on your TV or projector.", "reason": "invalid_input"}

        try:
            if not self._jellyfin_key_fn():
                raise ValueError("no Jellyfin API key")
        except Exception:
            return 503, {"ok": False, "error": MSG_NO_KEY, "reason": "no_api_key"}

        try:
            uid = self._quick_connect_user_id()
        except urllib.error.HTTPError:
            return 502, {"ok": False, "error": MSG_REJECTED, "reason": "jellyfin_error"}
        except (urllib.error.URLError, OSError, TimeoutError):
            return 502, {"ok": False, "error": MSG_UNREACHABLE, "reason": "unreachable"}
        except ValueError:
            uid = None
        if not uid:
            return 403, {"ok": False, "error": MSG_NO_USER, "reason": "no_user"}

        qs = urllib.parse.urlencode({"code": code, "userId": uid})
        try:
            self._jf_request("POST", f"/QuickConnect/Authorize?{qs}", timeout=8)
        except urllib.error.HTTPError as e:
            status = int(getattr(e, "code", 0) or 0)
            if status in (401, 403):
                if self._quick_connect_enabled() is False:
                    return 409, {"ok": False, "error": MSG_DISABLED, "reason": "disabled"}
                return 502, {"ok": False, "error": MSG_REJECTED, "reason": "jellyfin_error"}
            if status == 404:
                return 404, {"ok": False, "error": MSG_INVALID_CODE, "reason": "invalid_code"}
            if status == 400:
                return 400, {"ok": False, "error": MSG_INVALID_CODE, "reason": "invalid_code"}
            if self._quick_connect_enabled() is False:
                return 409, {"ok": False, "error": MSG_DISABLED, "reason": "disabled"}
            if status >= 500:
                # Jellyfin throws (500) when the code was already authorized.
                return 409, {"ok": False, "error": MSG_ALREADY_USED, "reason": "already_used"}
            return 502, {"ok": False, "error": f"Jellyfin returned HTTP {status}.", "reason": "jellyfin_error"}
        except (urllib.error.URLError, OSError, TimeoutError):
            return 502, {"ok": False, "error": MSG_UNREACHABLE, "reason": "unreachable"}
        except json.JSONDecodeError:
            # Non-JSON 2xx body; Jellyfin still accepted the request.
            pass
        return 200, {"ok": True, "user": self._jf_user_name()}
