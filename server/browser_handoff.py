"""Remote Browser Handoff backend for pc-api (/pc/api/browser-handoff/*).

Bridges `helium-pilot` (http://127.0.0.1:9223) with PC Control clients (Android Compose Chat UI,
/pc/api/events, /pc/api/chat/events, FCM push, and the self-contained dark mobile HTML5 fallback).

Security & privacy invariants:
- NEVER logs keystrokes, `text`, or `key` values sent to `/input`.
- All `/pc/api/browser-handoff/*` routes require standard pc-api auth (or a short-lived
  handoff-scoped view token `ht` minted only after authenticated access to `/view`).
- The local webhook `/pc/api/local/browser-handoff/notify` requires localhost + `X-PC-Local-Token`.
"""

from __future__ import annotations

import contextlib
import html
import http.client
import json
import os
import re
import secrets
import select
import socket
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from typing import Any, Callable, Iterator


DEFAULT_HELIUM_PILOT_URL = "http://127.0.0.1:9223"
DEFAULT_HELIUM_PILOT_TOKEN_FILE = os.path.join(
    os.path.expanduser("~"), ".config", "helium-pilot", "token"
)

_HANDOFF_ID_RE = re.compile(r"^[A-Za-z0-9_-]{3,80}$")
VALID_NOTIFY_EVENTS = frozenset({"created", "updated", "completed", "cancelled", "expired"})
TERMINAL_NOTIFY_EVENTS = frozenset({"completed", "cancelled", "expired"})
VALID_STATUSES = frozenset({"active", "done", "cancelled", "expired"})
TERMINAL_STATUSES = frozenset({"done", "cancelled", "expired"})
VALID_COMPLETE_STATUSES = frozenset({"done", "cancelled"})
VALID_INPUT_TYPES = frozenset(
    {
        "click",
        "mousedown",
        "mousemove",
        "mouseup",
        "wheel",
        "text",
        "key",
        "back",
        "forward",
        "reload",
    }
)
MAX_INPUT_EVENTS_PER_BATCH = 64
MAX_INPUT_TEXT_LEN = 2048
MAX_COMPLETE_NOTE_LEN = 500
VIEW_TOKEN_TTL_SEC = 900.0
MAX_VIEW_TOKENS = 256
MAX_WOKEN_IDS = 512


def is_valid_handoff_id(raw: Any) -> bool:
    return isinstance(raw, str) and bool(_HANDOFF_ID_RE.fullmatch(raw.strip()))


def _clip(s: Any, limit: int) -> str:
    txt = " ".join(str(s or "").split())
    return txt if len(txt) <= limit else txt[: limit - 1] + "…"


def _extract_domain(url: str) -> str:
    if not url:
        return ""
    try:
        host = urllib.parse.urlsplit(url).hostname or ""
        return host.strip().lower()
    except ValueError:
        return ""


def _safe_int(val: Any, default: int = 0) -> int:
    if isinstance(val, bool):
        return default
    try:
        return int(round(float(val)))
    except (TypeError, ValueError):
        return default


def _safe_float(val: Any, default: float = 0.0) -> float:
    if isinstance(val, bool):
        return default
    try:
        v = float(val)
        return v if v == v else default  # guard NaN
    except (TypeError, ValueError):
        return default


def normalize_session(raw: Any) -> dict[str, Any] | None:
    """Validate and normalize a HandoffSessionSummary dict."""
    if not isinstance(raw, dict):
        return None
    sid = str(raw.get("id") or "").strip()
    if not is_valid_handoff_id(sid):
        return None

    url = str(raw.get("url") or "").strip()[:2048]
    domain = str(raw.get("domain") or "").strip().lower()[:255] or _extract_domain(url)
    title = _clip(raw.get("title") or "", 200)
    reason = _clip(raw.get("reason") or "", 400)
    tab_id = str(raw.get("tab_id") or "").strip()[:200]

    raw_status = str(raw.get("status") or "active").strip().lower()
    status = raw_status if raw_status in VALID_STATUSES else "active"

    vp_raw = raw.get("viewport")
    vp_w = 1280
    vp_h = 800
    if isinstance(vp_raw, dict):
        w = _safe_int(vp_raw.get("width"), 1280)
        h = _safe_int(vp_raw.get("height"), 800)
        if 100 <= w <= 8192:
            vp_w = w
        if 100 <= h <= 8192:
            vp_h = h

    rect_raw = raw.get("captcha_rect")
    captcha_rect: dict[str, float] | None = None
    if isinstance(rect_raw, dict):
        rx = _safe_float(rect_raw.get("x"), -1.0)
        ry = _safe_float(rect_raw.get("y"), -1.0)
        rw = _safe_float(rect_raw.get("width"), 0.0)
        rh = _safe_float(rect_raw.get("height"), 0.0)
        if rw > 0.0 and rh > 0.0:
            captcha_rect = {
                "x": max(0.0, rx),
                "y": max(0.0, ry),
                "width": rw,
                "height": rh,
            }

    created_at = _safe_int(raw.get("created_at"), 0)
    expires_at = _safe_int(raw.get("expires_at"), 0)
    timed_out_wait = bool(raw.get("timed_out_wait", False))

    return {
        "id": sid,
        "tab_id": tab_id,
        "url": url,
        "title": title,
        "domain": domain,
        "reason": reason,
        "status": status,
        "viewport": {"width": vp_w, "height": vp_h},
        "captcha_rect": captcha_rect,
        "created_at": created_at,
        "expires_at": expires_at,
        "timed_out_wait": timed_out_wait,
    }


def _validate_single_input_event(ev: Any) -> tuple[dict[str, Any] | None, str | None]:
    """Validate one InputEvent without ever including sensitive text/key content in errors."""
    if not isinstance(ev, dict):
        return None, "input event must be a JSON object"
    ev_type = str(ev.get("type") or "").strip().lower()
    if ev_type not in VALID_INPUT_TYPES:
        return None, "unsupported input event type"

    cleaned: dict[str, Any] = {"type": ev_type}
    if ev_type in ("click", "mousedown", "mousemove", "mouseup"):
        if "x" not in ev or "y" not in ev:
            return None, "pointer event requires x and y"
        cleaned["x"] = _safe_float(ev.get("x"), 0.0)
        cleaned["y"] = _safe_float(ev.get("y"), 0.0)
        if ev.get("button") is not None:
            btn = str(ev.get("button") or "left").strip().lower()
            if btn in ("left", "middle", "right"):
                cleaned["button"] = btn
        if ev.get("clickCount") is not None:
            cleaned["clickCount"] = max(1, min(3, _safe_int(ev.get("clickCount"), 1)))
    elif ev_type == "wheel":
        cleaned["x"] = _safe_float(ev.get("x"), 0.0)
        cleaned["y"] = _safe_float(ev.get("y"), 0.0)
        cleaned["deltaX"] = _safe_float(ev.get("deltaX"), 0.0)
        cleaned["deltaY"] = _safe_float(ev.get("deltaY"), 0.0)
    elif ev_type == "text":
        txt = ev.get("text")
        if not isinstance(txt, str) or len(txt) == 0:
            return None, "text event requires non-empty text"
        if len(txt) > MAX_INPUT_TEXT_LEN:
            return None, "text input too long"
        cleaned["text"] = txt
    elif ev_type == "key":
        key = ev.get("key")
        if not isinstance(key, str) or not key.strip() or len(key) > 64:
            return None, "key event requires valid key name"
        cleaned["key"] = key.strip()
        if isinstance(ev.get("modifiers"), list):
            mods = [
                str(m).strip()
                for m in ev["modifiers"]
                if isinstance(m, str) and m.strip() in ("Alt", "Control", "Meta", "Shift")
            ]
            if mods:
                cleaned["modifiers"] = mods
    # back, forward, reload need no extra fields
    return cleaned, None


def validate_input_payload(body: Any) -> tuple[dict[str, Any] | None, str | None]:
    """Validate `{ event?: InputEvent, events?: InputEvent[] }` payload."""
    if not isinstance(body, dict):
        return None, "request body must be a JSON object"

    has_event = body.get("event") is not None
    has_events = body.get("events") is not None
    if not has_event and not has_events:
        return None, "event or events is required"

    out: dict[str, Any] = {}
    if has_event:
        cleaned, err = _validate_single_input_event(body.get("event"))
        if err or cleaned is None:
            return None, err or "invalid input event"
        out["event"] = cleaned
    if has_events:
        raw_list = body.get("events")
        if not isinstance(raw_list, list) or len(raw_list) == 0:
            return None, "events must be a non-empty list"
        if len(raw_list) > MAX_INPUT_EVENTS_PER_BATCH:
            return None, f"too many input events (max {MAX_INPUT_EVENTS_PER_BATCH})"
        cleaned_list: list[dict[str, Any]] = []
        for item in raw_list:
            cleaned, err = _validate_single_input_event(item)
            if err or cleaned is None:
                return None, err or "invalid input event"
            cleaned_list.append(cleaned)
        out["events"] = cleaned_list
    return out, None


class BrowserHandoffManager:
    """Thread-safe coordinator & proxy between `helium-pilot` and `pc-api`."""

    def __init__(
        self,
        *,
        base_url: str | None = None,
        token_file: str | None = None,
        token: str | None = None,
        push_notify_fn: Callable[[dict[str, Any], str], Any] | None = None,
        hub_publish_fn: Callable[[str, dict[str, Any]], Any] | None = None,
        chat_emit_fn: Callable[[str, dict[str, Any]], Any] | None = None,
        wake_fn: Callable[[dict[str, Any]], Any] | None = None,
        clock_ms: Callable[[], int] | None = None,
        mono_clock: Callable[[], float] | None = None,
        http_timeout: float = 5.0,
    ) -> None:
        self._explicit_base_url = base_url
        self._explicit_token_file = token_file
        self._explicit_token = token
        self.push_notify_fn = push_notify_fn
        self.hub_publish_fn = hub_publish_fn
        self.chat_emit_fn = chat_emit_fn
        self.wake_fn = wake_fn
        self._clock_ms = clock_ms or (lambda: int(time.time() * 1000))
        self._mono = mono_clock or time.monotonic
        self.http_timeout = max(0.5, float(http_timeout))

        self._lock = threading.Lock()
        self._sessions: dict[str, dict[str, Any]] = {}
        self._pending_reads: dict[object, set[str]] = {}
        self._woken_ids: list[str] = []
        self._woken_set: set[str] = set()
        self._view_tokens: dict[str, tuple[str, float]] = {}
        self._token_cache_sig: tuple[str, int, int] | None = None
        self._token_cache_val: str | None = None

    @property
    def base_url(self) -> str:
        raw = self._explicit_base_url or os.environ.get("HELIUM_PILOT_URL") or DEFAULT_HELIUM_PILOT_URL
        return raw.strip().rstrip("/")

    @property
    def token_file(self) -> str:
        raw = self._explicit_token_file or os.environ.get("HELIUM_PILOT_TOKEN_FILE") or DEFAULT_HELIUM_PILOT_TOKEN_FILE
        return os.path.abspath(os.path.expanduser(raw.strip()))

    def load_token(self) -> str | None:
        if self._explicit_token is not None:
            return self._explicit_token.strip() or None
        path = self.token_file
        try:
            st = os.stat(path)
        except OSError:
            with self._lock:
                self._token_cache_sig = None
                self._token_cache_val = None
            return None
        sig = (path, st.st_mtime_ns, st.st_size)
        with self._lock:
            if self._token_cache_sig == sig:
                return self._token_cache_val
        try:
            with open(path, encoding="utf-8") as f:
                val = f.read().strip() or None
        except OSError:
            return None
        with self._lock:
            self._token_cache_sig = sig
            self._token_cache_val = val
        return val

    def _auth_headers(self) -> dict[str, str]:
        tok = self.load_token()
        headers = {"Accept": "application/json"}
        if tok:
            headers["Authorization"] = f"Bearer {tok}"
        return headers

    # ---------------------------------------------------------------- Short-lived view tokens

    def mint_view_token(self, handoff_id: str, ttl_sec: float = VIEW_TOKEN_TTL_SEC) -> str:
        """Mint a short-lived token scoped strictly to `handoff_id` for the HTML5 fallback viewer."""
        if not is_valid_handoff_id(handoff_id):
            raise ValueError("invalid handoff id")
        tok = "hvt_" + secrets.token_urlsafe(24)
        now = self._mono()
        exp = now + max(30.0, min(1800.0, float(ttl_sec)))
        with self._lock:
            self._prune_view_tokens_locked(now)
            self._view_tokens[tok] = (handoff_id, exp)
            while len(self._view_tokens) > MAX_VIEW_TOKENS:
                oldest = min(self._view_tokens, key=lambda k: self._view_tokens[k][1])
                self._view_tokens.pop(oldest, None)
        return tok

    def validate_view_token(self, token: str | None, handoff_id: str) -> bool:
        """Verify that `token` is an unexpired viewer token scoped to `handoff_id`."""
        if not token or not isinstance(token, str) or not is_valid_handoff_id(handoff_id):
            return False
        cand = token.strip()
        if not cand.startswith("hvt_"):
            return False
        now = self._mono()
        with self._lock:
            self._prune_view_tokens_locked(now)
            entry = self._view_tokens.get(cand)
            if entry is None:
                return False
            bound_id, exp = entry
            if exp <= now:
                self._view_tokens.pop(cand, None)
                return False
            return secrets.compare_digest(bound_id, handoff_id)

    def _prune_view_tokens_locked(self, now: float) -> None:
        expired = [k for k, (_, exp) in self._view_tokens.items() if exp <= now]
        for k in expired:
            self._view_tokens.pop(k, None)

    # ---------------------------------------------------------------- In-memory store

    @contextlib.contextmanager
    def _track_changes(self) -> Iterator[set[str]]:
        """Track IDs changed during a GET, including completions of previously unseen IDs."""
        key = object()
        changed: set[str] = set()
        with self._lock:
            self._pending_reads[key] = changed
        try:
            yield changed
        finally:
            with self._lock:
                del self._pending_reads[key]

    def _mark_changed_locked(self, sid: str) -> None:
        for changed in self._pending_reads.values():
            changed.add(sid)

    def _prune_expired_locked(self, now_ms: int) -> None:
        stale = [
            sid
            for sid, sess in self._sessions.items()
            if sess.get("status") != "active"
            or (int(sess.get("expires_at") or 0) > 0 and int(sess["expires_at"]) <= now_ms)
        ]
        for sid in stale:
            self._sessions.pop(sid, None)

    def _sorted_active_locked(self, now_ms: int) -> list[dict[str, Any]]:
        self._prune_expired_locked(now_ms)
        items = [dict(s) for s in self._sessions.values()]
        items.sort(key=lambda x: (int(x.get("created_at") or 0), str(x.get("id") or "")))
        return items

    def list_active_cached(self) -> list[dict[str, Any]]:
        """Non-blocking snapshot of active non-expired handoffs (used by chat hot paths)."""
        now_ms = self._clock_ms()
        with self._lock:
            return self._sorted_active_locked(now_ms)

    def has_active(self) -> bool:
        return bool(self.list_active_cached())

    def get_cached(self, handoff_id: str) -> dict[str, Any] | None:
        if not is_valid_handoff_id(handoff_id):
            return None
        now_ms = self._clock_ms()
        with self._lock:
            self._prune_expired_locked(now_ms)
            s = self._sessions.get(handoff_id)
            return dict(s) if s is not None else None

    def _broadcast(self, payload: dict[str, Any]) -> None:
        if self.hub_publish_fn is not None:
            try:
                self.hub_publish_fn("browser_handoff", payload)
            except Exception as exc:
                print(f"browser-handoff hub publish error: {type(exc).__name__}", file=sys.stderr, flush=True)
        if self.chat_emit_fn is not None:
            try:
                self.chat_emit_fn("browser_handoff", payload)
            except Exception as exc:
                print(f"browser-handoff chat emit error: {type(exc).__name__}", file=sys.stderr, flush=True)

    # ---------------------------------------------------------------- Local webhook

    def handle_notify(self, body: Any) -> tuple[int, dict[str, Any]]:
        """Handle POST /pc/api/local/browser-handoff/notify from `helium-pilot`."""
        if not isinstance(body, dict):
            return 400, {"error": "body must be a JSON object"}

        event = str(body.get("event") or "").strip().lower()
        if event not in VALID_NOTIFY_EVENTS:
            return 400, {"error": f"invalid event (expected one of: {', '.join(sorted(VALID_NOTIFY_EVENTS))})"}

        raw_session = body.get("session")
        norm = normalize_session(raw_session)
        if norm is None:
            return 400, {"error": "valid session with id is required"}

        sid = norm["id"]
        now_ms = self._clock_ms()
        explicit_timed_out = body.get("timed_out_wait")

        with self._lock:
            self._mark_changed_locked(sid)
            prev = self._sessions.get(sid)
            if explicit_timed_out is not None:
                timed_out_wait = bool(explicit_timed_out)
            elif norm.get("timed_out_wait"):
                timed_out_wait = True
            elif prev is not None and prev.get("timed_out_wait"):
                timed_out_wait = True
            else:
                timed_out_wait = False
            norm["timed_out_wait"] = timed_out_wait

            is_terminal = event in TERMINAL_NOTIFY_EVENTS or norm["status"] in TERMINAL_STATUSES
            if is_terminal:
                if event == "completed":
                    norm["status"] = "done"
                elif event == "cancelled":
                    norm["status"] = "cancelled"
                elif event == "expired":
                    norm["status"] = "expired"
                self._sessions.pop(sid, None)
            else:
                norm["status"] = "active"
                self._sessions[sid] = dict(norm)

            active_sessions = self._sorted_active_locked(now_ms)

        sse_payload = {
            "type": "browser_handoff",
            "event": event,
            "session": norm,
            "sessions": active_sessions,
            "timed_out_wait": timed_out_wait,
            "ts": int(now_ms // 1000),
        }
        self._broadcast(sse_payload)

        # FCM push notification on creation (and silent dismissal on terminal transition)
        if self.push_notify_fn is not None:
            if event == "created" or event in TERMINAL_NOTIFY_EVENTS:
                try:
                    self.push_notify_fn(norm, event)
                except Exception as exc:
                    print(f"browser-handoff push error: {type(exc).__name__}", file=sys.stderr, flush=True)

        # Wake agent ONLY when event == "completed" AND timed_out_wait == True (deduped per handoff_id)
        woke = False
        if event == "completed" and timed_out_wait and self.wake_fn is not None:
            should_wake = False
            with self._lock:
                if sid not in self._woken_set:
                    self._woken_set.add(sid)
                    self._woken_ids.append(sid)
                    while len(self._woken_ids) > MAX_WOKEN_IDS:
                        evicted = self._woken_ids.pop(0)
                        self._woken_set.discard(evicted)
                    should_wake = True
            if should_wake:
                target_desc = norm.get("url") or norm.get("domain") or "the browser tab"
                wake_msg = f"Browser handoff {sid} completed by user on {target_desc}. Resume the task."
                try:
                    self.wake_fn({"text": wake_msg})
                    woke = True
                except Exception as exc:
                    print(f"browser-handoff wake error: {type(exc).__name__}", file=sys.stderr, flush=True)

        return 200, {
            "ok": True,
            "event": event,
            "id": sid,
            "woke": woke,
            "active_count": len(active_sessions),
        }

    # ---------------------------------------------------------------- Upstream JSON proxy

    def _upstream_json(
        self,
        method: str,
        subpath: str,
        payload: dict[str, Any] | None = None,
        *,
        timeout: float | None = None,
        sensitive: bool = False,
    ) -> tuple[int, dict[str, Any]]:
        url = f"{self.base_url}{subpath}"
        headers = self._auth_headers()
        data: bytes | None = None
        if payload is not None:
            data = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
            headers["Content-Type"] = "application/json; charset=utf-8"

        req = urllib.request.Request(url, data=data, headers=headers, method=method)
        eff_timeout = self.http_timeout if timeout is None else max(0.5, float(timeout))
        try:
            with urllib.request.urlopen(req, timeout=eff_timeout) as resp:
                raw = resp.read(2 * 1024 * 1024)
                code = int(getattr(resp, "status", 200))
                if not raw.strip():
                    return code, {"ok": True}
                try:
                    parsed = json.loads(raw.decode("utf-8", errors="replace"))
                    return code, parsed if isinstance(parsed, dict) else {"data": parsed}
                except ValueError:
                    return 502, {"error": "invalid upstream JSON from helium-pilot"}
        except urllib.error.HTTPError as err:
            err_code = int(err.code)
            err_body: dict[str, Any] = {"error": f"helium-pilot HTTP {err_code}"}
            try:
                raw = err.read(64 * 1024)
                if raw:
                    parsed = json.loads(raw.decode("utf-8", errors="replace"))
                    if isinstance(parsed, dict) and parsed.get("error"):
                        err_body = {"error": str(parsed["error"])[:300]}
            except Exception:
                pass
            finally:
                try:
                    err.close()
                except Exception:
                    pass
            return err_code, err_body
        except (OSError, ValueError) as exc:
            if sensitive:
                # Never log sensitive details
                return 503, {"error": "helium-pilot unavailable"}
            return 503, {"error": f"helium-pilot unavailable: {type(exc).__name__}"}

    def list_active(self) -> tuple[int, dict[str, Any]]:
        """GET /pc/api/browser-handoff/active — reconcile live sessions from helium-pilot."""
        with self._track_changes() as changed:
            code, data = self._upstream_json("GET", "/handoff", timeout=min(self.http_timeout, 3.0))
            raw_sessions = data.get("sessions")
            if code != 200 or not isinstance(raw_sessions, list):
                # Only a successful listing can establish that a handoff has disappeared.
                return 200, {"sessions": self.list_active_cached(), "reachable": False}

            live = {}
            for item in raw_sessions:
                norm = normalize_session(item)
                if norm is not None and norm["status"] == "active":
                    live[norm["id"]] = norm

            with self._lock:
                # Merge unrelated sessions even when a webhook raced this request.
                for sid in (self._sessions.keys() | live.keys()) - changed:
                    prev = self._sessions.get(sid)
                    sess = live.get(sid)
                    if sess is not None and prev and prev.get("timed_out_wait"):
                        sess["timed_out_wait"] = True
                    if sess != prev:
                        self._mark_changed_locked(sid)
                        if sess is None:
                            self._sessions.pop(sid, None)
                        else:
                            self._sessions[sid] = sess
                active_list = self._sorted_active_locked(self._clock_ms())

        return 200, {"sessions": active_list, "reachable": True}

    def get_session(self, handoff_id: str) -> tuple[int, dict[str, Any]]:
        """GET /pc/api/browser-handoff/<id> — proxy status JSON from helium-pilot."""
        if not is_valid_handoff_id(handoff_id):
            return 400, {"error": "invalid handoff id"}
        with self._track_changes() as changed:
            code, data = self._upstream_json("GET", f"/handoff/{urllib.parse.quote(handoff_id, safe='')}")
            norm = normalize_session(data) if code == 200 else None
            if code == 200 and (norm is None or norm["id"] != handoff_id):
                return 502, {"error": "invalid handoff session from helium-pilot"}
            if norm is not None or code == 404:
                with self._lock:
                    if handoff_id in changed:
                        current = self._sessions.get(handoff_id)
                        if current is not None:
                            return 200, dict(current)
                        if norm is not None and norm["status"] == "active":
                            return 404, {"error": "handoff no longer active"}
                    self._mark_changed_locked(handoff_id)
                    if norm is not None and norm["status"] == "active":
                        self._sessions[handoff_id] = dict(norm)
                    else:
                        self._sessions.pop(handoff_id, None)
            return code, norm if norm is not None else data

    def send_input(self, handoff_id: str, body: Any) -> tuple[int, dict[str, Any]]:
        """POST /pc/api/browser-handoff/<id>/input — validate & proxy without logging keystrokes."""
        if not is_valid_handoff_id(handoff_id):
            return 400, {"error": "invalid handoff id"}
        cleaned, err = validate_input_payload(body)
        if err or cleaned is None:
            return 400, {"error": err or "invalid input payload"}
        try:
            return self._upstream_json(
                "POST",
                f"/handoff/{urllib.parse.quote(handoff_id, safe='')}/input",
                payload=cleaned,
                sensitive=True,
            )
        finally:
            # Scrub references to sensitive input strings promptly.
            if isinstance(cleaned, dict):
                ev = cleaned.get("event")
                if isinstance(ev, dict):
                    ev.clear()
                evs = cleaned.get("events")
                if isinstance(evs, list):
                    for item in evs:
                        if isinstance(item, dict):
                            item.clear()
                    evs.clear()
                cleaned.clear()

    def complete_session(self, handoff_id: str, body: Any) -> tuple[int, dict[str, Any]]:
        """POST /pc/api/browser-handoff/<id>/complete — proxy {status, note?} & update local state."""
        if not is_valid_handoff_id(handoff_id):
            return 400, {"error": "invalid handoff id"}
        if not isinstance(body, dict):
            return 400, {"error": "body must be a JSON object"}

        status = str(body.get("status") or "").strip().lower()
        if status not in VALID_COMPLETE_STATUSES:
            return 400, {"error": "status must be 'done' or 'cancelled'"}

        payload: dict[str, Any] = {"status": status}
        raw_note = body.get("note")
        if isinstance(raw_note, str) and raw_note.strip():
            payload["note"] = raw_note.strip()[:MAX_COMPLETE_NOTE_LEN]

        code, data = self._upstream_json(
            "POST",
            f"/handoff/{urllib.parse.quote(handoff_id, safe='')}/complete",
            payload=payload,
        )
        if 200 <= code < 300:
            now_ms = self._clock_ms()
            with self._lock:
                self._mark_changed_locked(handoff_id)
                prev = self._sessions.pop(handoff_id, None)
                active_sessions = self._sorted_active_locked(now_ms)
            if prev is not None:
                updated = {**prev, "status": status}
                ev_name = "completed" if status == "done" else "cancelled"
                self._broadcast(
                    {
                        "type": "browser_handoff",
                        "event": ev_name,
                        "session": updated,
                        "sessions": active_sessions,
                        "timed_out_wait": bool(updated.get("timed_out_wait", False)),
                        "ts": int(now_ms // 1000),
                    }
                )
        return code, data

    # ---------------------------------------------------------------- Zero-buffering SSE proxy

    def proxy_stream(self, handoff_id: str, handler: Any) -> None:
        """Stream SSE line-by-line from helium-pilot `/handoff/<id>/stream` with zero buffering
        and immediate upstream socket teardown when the client disconnects."""
        if not is_valid_handoff_id(handoff_id):
            handler.send_json(400, {"error": "invalid handoff id"})
            return

        parsed = urllib.parse.urlsplit(self.base_url)
        scheme = (parsed.scheme or "http").lower()
        host = parsed.hostname or "127.0.0.1"
        port = parsed.port or (443 if scheme == "https" else 80)
        base_path = (parsed.path or "").rstrip("/")
        target_path = f"{base_path}/handoff/{urllib.parse.quote(handoff_id, safe='')}/stream"

        headers = {
            "Accept": "text/event-stream",
            "Cache-Control": "no-cache",
            "Connection": "close",
        }
        tok = self.load_token()
        if tok:
            headers["Authorization"] = f"Bearer {tok}"

        conn: http.client.HTTPConnection | None = None
        resp: http.client.HTTPResponse | None = None
        try:
            conn_cls = http.client.HTTPSConnection if scheme == "https" else http.client.HTTPConnection
            conn = conn_cls(host, port, timeout=self.http_timeout)
            conn.request("GET", target_path, headers=headers)
            resp = conn.getresponse()

            if resp.status != 200:
                err_code = int(resp.status)
                raw = resp.read(64 * 1024)
                err_payload: dict[str, Any] = {"error": f"helium-pilot HTTP {err_code}"}
                if raw:
                    try:
                        decoded = json.loads(raw.decode("utf-8", errors="replace"))
                        if isinstance(decoded, dict) and decoded.get("error"):
                            err_payload = {"error": str(decoded["error"])[:300]}
                    except ValueError:
                        pass
                handler.send_json(err_code, err_payload)
                return

            # Configure low-latency streaming sockets
            if conn.sock is not None:
                try:
                    conn.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                except OSError:
                    pass
                conn.sock.settimeout(None)
            client_sock = getattr(handler, "connection", None)
            if client_sock is not None:
                try:
                    client_sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                except OSError:
                    pass

            handler.send_response(200)
            handler.send_header("Content-Type", "text/event-stream")
            handler.send_header("Cache-Control", "no-cache")
            handler.send_header("X-Accel-Buffering", "no")
            handler.send_header("Connection", "close")
            handler.end_headers()
            handler.close_connection = True
            handler.wfile.flush()

            up_sock = conn.sock
            while True:
                # Poll upstream + client sockets so client disconnect tears down upstream immediately
                # even when upstream is idle between frames.
                if up_sock is not None and client_sock is not None:
                    # First drain any bytes already buffered inside resp.fp before waiting in select.
                    fp = getattr(resp, "fp", None)
                    has_buffered = bool(fp is not None and hasattr(fp, "peek") and fp.peek(1))
                    if not has_buffered:
                        try:
                            rlist, _, _ = select.select([up_sock, client_sock], [], [], 1.0)
                        except (OSError, ValueError):
                            break
                        if client_sock in rlist:
                            try:
                                peeked = client_sock.recv(1, socket.MSG_PEEK)
                                if not peeked:
                                    # Client closed connection cleanly
                                    break
                            except OSError:
                                break
                        if up_sock not in rlist:
                            continue

                line = resp.readline()
                if not line:
                    break
                handler.wfile.write(line)
                # Flush on every SSE event delimiter (blank line) or comment ping for zero latency
                if line in (b"\n", b"\r\n") or line.startswith(b":"):
                    handler.wfile.flush()
        except (BrokenPipeError, ConnectionResetError, OSError):
            pass
        finally:
            if resp is not None:
                try:
                    resp.close()
                except Exception:
                    pass
            if conn is not None:
                try:
                    conn.close()
                except Exception:
                    pass

    # ---------------------------------------------------------------- Mobile HTML5 Fallback Viewer

    def render_viewer_html(
        self,
        handoff_id: str,
        view_token: str,
        session: dict[str, Any] | None = None,
    ) -> str:
        """Render the self-contained, mobile-first restrained dark HTML5 viewer fallback."""
        sess = session or self.get_cached(handoff_id) or {
            "id": handoff_id,
            "domain": "",
            "url": "",
            "reason": "",
            "status": "active",
            "viewport": {"width": 1280, "height": 800},
            "captcha_rect": None,
            "expires_at": 0,
        }
        title_domain = html.escape(str(sess.get("domain") or "Browser Handoff"))
        boot_json = json.dumps(
            {
                "id": handoff_id,
                "token": view_token,
                "session": sess,
            },
            ensure_ascii=False,
        ).replace("</", "<\\/")

        return _VIEWER_HTML_TEMPLATE.replace("__TITLE_DOMAIN__", title_domain).replace(
            "__BOOT_JSON__", boot_json
        )


_VIEWER_HTML_TEMPLATE = """<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no,viewport-fit=cover" />
<meta name="theme-color" content="#000000" />
<title>__TITLE_DOMAIN__ · Browser Handoff</title>
<style>
  :root {
    --bg: #000000;
    --surface: #141414;
    --raised: #1F1F1F;
    --hairline: #262626;
    --text: #F5F5F5;
    --dim: #A8A8A8;
    --faint: #707070;
    --accent: #3DDC97;
    --accent-soft: rgba(61, 220, 151, 0.16);
    --warn: #F2B544;
    --bad: #F2685A;
    --bad-soft: rgba(242, 104, 90, 0.16);
  }
  * { box-sizing: border-box; -webkit-tap-highlight-color: transparent; }
  html, body {
    margin: 0; padding: 0; width: 100%; height: 100%;
    background: var(--bg); color: var(--text);
    font-family: system-ui, -apple-system, Roboto, sans-serif;
    overflow: hidden; overscroll-behavior: none; user-select: none;
  }
  .app {
    display: flex; flex-direction: column; width: 100%; height: 100dvh;
    padding-top: env(safe-area-inset-top);
    padding-bottom: env(safe-area-inset-bottom);
    background: var(--bg);
  }
  .bar {
    display: flex; align-items: center; gap: 8px;
    background: var(--surface); border-bottom: 1px solid var(--hairline);
    padding: 8px 12px; min-height: 52px; flex-shrink: 0;
  }
  .bar.bottom {
    border-bottom: none; border-top: 1px solid var(--hairline);
    padding: 8px 10px; justify-content: space-between; gap: 6px;
  }
  .meta { flex: 1; min-width: 0; }
  .domain {
    font-size: 14px; font-weight: 600; color: var(--text);
    white-space: nowrap; overflow: hidden; text-overflow: ellipsis;
  }
  .sub {
    display: flex; align-items: center; gap: 6px; margin-top: 2px;
    font-size: 12px; color: var(--dim);
    font-variant-numeric: tabular-nums;
  }
  .dot {
    width: 7px; height: 7px; border-radius: 999px; background: var(--accent); flex-shrink: 0;
  }
  .dot.warn { background: var(--warn); }
  .dot.bad { background: var(--bad); }
  .btn {
    appearance: none; border: 1px solid var(--hairline); background: var(--raised);
    color: var(--text); border-radius: 12px; height: 38px; padding: 0 12px;
    font: 500 13px/1 system-ui, -apple-system, Roboto, sans-serif;
    display: inline-flex; align-items: center; justify-content: center; gap: 6px;
    cursor: pointer; flex-shrink: 0;
  }
  .btn:active { opacity: 0.78; }
  .btn.icon { width: 38px; padding: 0; }
  .btn.active {
    background: var(--accent-soft); border-color: var(--accent); color: var(--accent);
  }
  .btn.primary {
    background: var(--accent); border-color: var(--accent); color: #000000;
    font-weight: 600; padding: 0 16px;
  }
  .btn.danger {
    background: var(--bad-soft); border-color: transparent; color: var(--bad);
  }
  .btn:disabled { opacity: 0.4; pointer-events: none; }
  .stage-wrap {
    position: relative; flex: 1; min-height: 0; width: 100%;
    background: var(--bg); overflow: hidden; touch-action: none;
  }
  #stage {
    position: absolute; inset: 0; width: 100%; height: 100%;
    display: block; touch-action: none;
  }
  .reason-strip {
    background: var(--surface); border-bottom: 1px solid var(--hairline);
    padding: 6px 12px; font-size: 12.5px; color: var(--dim);
    white-space: nowrap; overflow: hidden; text-overflow: ellipsis;
  }
  .kbd-bar {
    display: none; align-items: center; gap: 6px;
    background: var(--surface); border-top: 1px solid var(--hairline);
    padding: 8px 10px; flex-shrink: 0;
  }
  .kbd-bar.open { display: flex; }
  .kbd-input {
    flex: 1; min-width: 0; height: 40px; border-radius: 12px;
    border: 1px solid var(--hairline); background: var(--bg); color: var(--text);
    padding: 0 12px; font: 400 14px/1 system-ui, -apple-system, Roboto, sans-serif;
    outline: none;
  }
  .kbd-input:focus { border-color: var(--accent); }
  .overlay {
    position: absolute; inset: 0; display: flex; flex-direction: column;
    align-items: center; justify-content: center; gap: 10px;
    background: rgba(0, 0, 0, 0.84); padding: 24px; text-align: center;
  }
  .overlay.hidden { display: none; }
  .overlay-title { font-size: 16px; font-weight: 600; color: var(--text); }
  .overlay-sub { font-size: 13px; color: var(--dim); max-width: 320px; }
  .tap-ring {
    position: absolute; width: 26px; height: 26px; border-radius: 999px;
    border: 2px solid var(--accent); pointer-events: none;
    transform: translate(-50%, -50%) scale(0.6); opacity: 0;
    transition: transform 0.22s ease-out, opacity 0.22s ease-out;
  }
  .tap-ring.show { transform: translate(-50%, -50%) scale(1.25); opacity: 0.9; }
</style>
</head>
<body>
<div class="app">
  <div class="bar">
    <button class="btn icon" id="btnBack" title="Back" aria-label="Back">&#8592;</button>
    <button class="btn icon" id="btnReload" title="Reload" aria-label="Reload">&#8635;</button>
    <div class="meta">
      <div class="domain" id="elDomain">__TITLE_DOMAIN__</div>
      <div class="sub">
        <span class="dot" id="elDot"></span>
        <span id="elStatus">Connecting</span>
        <span id="elTimer"></span>
      </div>
    </div>
    <button class="btn" id="btnResetZoom" style="display:none">1x</button>
  </div>
  <div class="reason-strip" id="elReason" style="display:none"></div>
  <div class="stage-wrap" id="stageWrap">
    <canvas id="stage"></canvas>
    <div class="tap-ring" id="tapRing"></div>
    <div class="overlay" id="overlay">
      <div class="overlay-title" id="ovTitle">Connecting to browser…</div>
      <div class="overlay-sub" id="ovSub">Waiting for live frame stream.</div>
    </div>
  </div>
  <div class="kbd-bar" id="kbdBar">
    <button class="btn icon" id="btnMask" title="Toggle visibility" aria-label="Toggle visibility">&#9673;</button>
    <input class="kbd-input" id="kbdInput" type="password" placeholder="Private input (password / OTP)…"
           autocomplete="off" autocorrect="off" autocapitalize="off" spellcheck="false" />
    <button class="btn" id="btnBksp" title="Backspace" aria-label="Backspace">&#9003;</button>
    <button class="btn" id="btnEnter" title="Enter" aria-label="Enter">&#8629;</button>
    <button class="btn primary" id="btnSendText">Send</button>
  </div>
  <div class="bar bottom">
    <div style="display:flex;gap:6px;align-items:center;min-width:0;overflow-x:auto;">
      <button class="btn" id="btnKbd">Keys</button>
      <button class="btn" id="btnDrag">Scroll</button>
      <button class="btn" id="btnCaptcha" style="display:none">Zoom CAPTCHA</button>
    </div>
    <div style="display:flex;gap:6px;align-items:center;flex-shrink:0;">
      <button class="btn danger" id="btnCancel">Cancel</button>
      <button class="btn primary" id="btnDone">Done</button>
    </div>
  </div>
</div>
<script>
(() => {
  const BOOT = __BOOT_JSON__;
  const ID = BOOT.id;
  const TOKEN = BOOT.token;
  let session = BOOT.session || {};
  let vpW = (session.viewport && session.viewport.width) || 1280;
  let vpH = (session.viewport && session.viewport.height) || 800;

  const canvas = document.getElementById('stage');
  const ctx = canvas.getContext('2d');
  const stageWrap = document.getElementById('stageWrap');
  const tapRing = document.getElementById('tapRing');
  const overlay = document.getElementById('overlay');
  const ovTitle = document.getElementById('ovTitle');
  const ovSub = document.getElementById('ovSub');
  const elDomain = document.getElementById('elDomain');
  const elDot = document.getElementById('elDot');
  const elStatus = document.getElementById('elStatus');
  const elTimer = document.getElementById('elTimer');
  const elReason = document.getElementById('elReason');
  const btnCaptcha = document.getElementById('btnCaptcha');
  const btnResetZoom = document.getElementById('btnResetZoom');
  const btnDrag = document.getElementById('btnDrag');
  const btnKbd = document.getElementById('btnKbd');
  const kbdBar = document.getElementById('kbdBar');
  const kbdInput = document.getElementById('kbdInput');
  const btnMask = document.getElementById('btnMask');
  const btnDone = document.getElementById('btnDone');
  const btnCancel = document.getElementById('btnCancel');

  let scale = 1, offX = 0, offY = 0;
  let dragMode = false;
  let masked = true;
  let terminated = false;
  let lastImg = null;
  let es = null;

  function fitMetrics() {
    const w = stageWrap.clientWidth || 1;
    const h = stageWrap.clientHeight || 1;
    const fitScale = Math.min(w / vpW, h / vpH);
    const fw = vpW * fitScale, fh = vpH * fitScale;
    const ox = (w - fw) / 2, oy = (h - fh) / 2;
    return { w, h, fitScale, fw, fh, ox, oy };
  }

  function clampPan() {
    const m = fitMetrics();
    const limX = Math.max(0, (m.fw * scale - m.w) / 2);
    const limY = Math.max(0, (m.fh * scale - m.h) / 2);
    offX = Math.max(-limX, Math.min(limX, offX));
    offY = Math.max(-limY, Math.min(limY, offY));
    btnResetZoom.style.display = scale > 1.05 ? '' : 'none';
  }

  function draw() {
    const dpr = Math.min(window.devicePixelRatio || 1, 2);
    const w = stageWrap.clientWidth || 1;
    const h = stageWrap.clientHeight || 1;
    if (canvas.width !== Math.round(w * dpr) || canvas.height !== Math.round(h * dpr)) {
      canvas.width = Math.round(w * dpr);
      canvas.height = Math.round(h * dpr);
    }
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.fillStyle = '#000000';
    ctx.fillRect(0, 0, w, h);
    if (!lastImg) return;
    const m = fitMetrics();
    ctx.save();
    ctx.translate(w / 2 + offX, h / 2 + offY);
    ctx.scale(scale, scale);
    ctx.translate(-w / 2, -h / 2);
    ctx.drawImage(lastImg, m.ox, m.oy, m.fw, m.fh);
    ctx.restore();
  }

  function clientToViewport(cx, cy) {
    const r = stageWrap.getBoundingClientRect();
    const lx = cx - r.left, ly = cy - r.top;
    const m = fitMetrics();
    const px = (lx - m.w / 2 - offX) / scale + m.w / 2;
    const py = (ly - m.h / 2 - offY) / scale + m.h / 2;
    const vx = Math.max(0, Math.min(vpW, Math.round((px - m.ox) / m.fitScale)));
    const vy = Math.max(0, Math.min(vpH, Math.round((py - m.oy) / m.fitScale)));
    return { x: vx, y: vy, lx, ly };
  }

  function showTap(lx, ly) {
    tapRing.style.left = lx + 'px';
    tapRing.style.top = ly + 'px';
    tapRing.classList.remove('show');
    void tapRing.offsetWidth;
    tapRing.classList.add('show');
    setTimeout(() => tapRing.classList.remove('show'), 220);
  }

  function sendInput(ev) {
    if (terminated) return;
    fetch('/pc/api/browser-handoff/' + encodeURIComponent(ID) + '/input', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-Handoff-Token': TOKEN },
      body: JSON.stringify({ event: ev }),
    }).catch(() => {});
  }

  async function complete(status) {
    if (terminated) return;
    btnDone.disabled = true;
    btnCancel.disabled = true;
    try {
      await fetch('/pc/api/browser-handoff/' + encodeURIComponent(ID) + '/complete', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'X-Handoff-Token': TOKEN },
        body: JSON.stringify({ status }),
      });
    } catch (_) {}
    finishUi(status === 'done' ? 'Done — agent resumed' : 'Handoff cancelled');
  }

  function finishUi(msg) {
    terminated = true;
    if (es) { try { es.close(); } catch (_) {} es = null; }
    elDot.className = 'dot warn';
    elStatus.textContent = msg;
    ovTitle.textContent = msg;
    ovSub.textContent = 'You can close this tab now.';
    overlay.classList.remove('hidden');
    btnDone.disabled = true;
    btnCancel.disabled = true;
  }

  function applySession(s) {
    if (!s) return;
    session = Object.assign({}, session, s);
    if (session.viewport && session.viewport.width && session.viewport.height) {
      vpW = session.viewport.width;
      vpH = session.viewport.height;
    }
    elDomain.textContent = session.domain || 'Browser Handoff';
    if (session.reason) {
      elReason.textContent = session.reason;
      elReason.style.display = '';
    }
    btnCaptcha.style.display = session.captcha_rect ? '' : 'none';
    if (session.status && session.status !== 'active') {
      finishUi('Session ' + session.status);
    }
  }

  function zoomCaptcha() {
    const cr = session.captcha_rect;
    if (!cr || !cr.width || !cr.height) return;
    const m = fitMetrics();
    const pad = 0.25;
    const bw = cr.width * (1 + 2 * pad);
    const bh = cr.height * (1 + 2 * pad);
    scale = Math.max(1.5, Math.min(5, Math.min(m.w / (bw * m.fitScale), m.h / (bh * m.fitScale))));
    const cx = m.ox + (cr.x + cr.width / 2) * m.fitScale;
    const cy = m.oy + (cr.y + cr.height / 2) * m.fitScale;
    offX = -(cx - m.w / 2) * scale;
    offY = -(cy - m.h / 2) * scale;
    clampPan();
    draw();
  }

  function updateTimer() {
    const exp = Number(session.expires_at || 0);
    if (!exp) { elTimer.textContent = ''; return; }
    const rem = Math.max(0, Math.floor((exp - Date.now()) / 1000));
    const mm = String(Math.floor(rem / 60)).padStart(2, '0');
    const ss = String(rem % 60).padStart(2, '0');
    elTimer.textContent = '· ' + mm + ':' + ss;
    elTimer.style.color = rem <= 15 ? 'var(--bad)' : (rem <= 60 ? 'var(--warn)' : 'var(--dim)');
  }
  setInterval(updateTimer, 1000);

  // Pointer & pinch/pan/scroll/drag gestures
  const pointers = new Map();
  let startPos = null, moved = false, multi = false, dragActive = false;
  let lastPinchDist = 0, lastCentroid = null, lastMoveSent = 0, scrollAccX = 0, scrollAccY = 0, lastWheelSent = 0;

  stageWrap.addEventListener('pointerdown', (e) => {
    if (terminated) return;
    stageWrap.setPointerCapture(e.pointerId);
    pointers.set(e.pointerId, { x: e.clientX, y: e.clientY });
    if (pointers.size === 1) {
      startPos = { x: e.clientX, y: e.clientY };
      moved = false; multi = false; dragActive = false;
      scrollAccX = 0; scrollAccY = 0;
    } else if (pointers.size === 2) {
      multi = true;
      if (dragActive) {
        const pt = clientToViewport(e.clientX, e.clientY);
        sendInput({ type: 'mouseup', x: pt.x, y: pt.y });
        dragActive = false;
      }
      const pts = Array.from(pointers.values());
      lastPinchDist = Math.hypot(pts[0].x - pts[1].x, pts[0].y - pts[1].y) || 1;
      lastCentroid = { x: (pts[0].x + pts[1].x) / 2, y: (pts[0].y + pts[1].y) / 2 };
    }
  });

  stageWrap.addEventListener('pointermove', (e) => {
    if (!pointers.has(e.pointerId) || terminated) return;
    const prev = pointers.get(e.pointerId);
    const dx = e.clientX - prev.x, dy = e.clientY - prev.y;
    pointers.set(e.pointerId, { x: e.clientX, y: e.clientY });

    if (pointers.size === 2) {
      const pts = Array.from(pointers.values());
      const dist = Math.hypot(pts[0].x - pts[1].x, pts[0].y - pts[1].y) || 1;
      const cent = { x: (pts[0].x + pts[1].x) / 2, y: (pts[0].y + pts[1].y) / 2 };
      const ratio = dist / (lastPinchDist || dist);
      const nextScale = Math.max(1, Math.min(5, scale * ratio));
      const r = stageWrap.getBoundingClientRect();
      const cx = cent.x - r.left - r.width / 2;
      const cy = cent.y - r.top - r.height / 2;
      const sf = nextScale / scale;
      offX = cx - (cx - offX) * sf + (cent.x - lastCentroid.x);
      offY = cy - (cy - offY) * sf + (cent.y - lastCentroid.y);
      scale = nextScale;
      lastPinchDist = dist; lastCentroid = cent;
      clampPan(); draw();
      return;
    }

    if (pointers.size === 1 && !multi && startPos) {
      if (!moved && Math.hypot(e.clientX - startPos.x, e.clientY - startPos.y) > 8) moved = true;
      if (!moved) return;
      const now = performance.now();
      if (dragMode) {
        if (!dragActive) {
          const sp = clientToViewport(startPos.x, startPos.y);
          sendInput({ type: 'mousedown', x: sp.x, y: sp.y });
          dragActive = true; lastMoveSent = now;
        }
        if (now - lastMoveSent >= 40) {
          const pt = clientToViewport(e.clientX, e.clientY);
          sendInput({ type: 'mousemove', x: pt.x, y: pt.y });
          lastMoveSent = now;
        }
      } else if (scale > 1.02) {
        offX += dx; offY += dy;
        clampPan(); draw();
      } else {
        scrollAccX -= dx; scrollAccY -= dy;
        if (now - lastWheelSent >= 50 && (Math.abs(scrollAccX) >= 8 || Math.abs(scrollAccY) >= 8)) {
          const pt = clientToViewport(e.clientX, e.clientY);
          sendInput({ type: 'wheel', x: pt.x, y: pt.y, deltaX: Math.round(scrollAccX), deltaY: Math.round(scrollAccY) });
          scrollAccX = 0; scrollAccY = 0; lastWheelSent = now;
        }
      }
    }
  });

  function onPointerEnd(e) {
    if (!pointers.has(e.pointerId)) return;
    pointers.delete(e.pointerId);
    if (pointers.size === 0) {
      if (dragActive) {
        const pt = clientToViewport(e.clientX, e.clientY);
        sendInput({ type: 'mouseup', x: pt.x, y: pt.y });
        dragActive = false;
      } else if (!moved && !multi && startPos && !terminated) {
        const pt = clientToViewport(startPos.x, startPos.y);
        showTap(pt.lx, pt.ly);
        sendInput({ type: 'click', x: pt.x, y: pt.y });
      }
      startPos = null; moved = false; multi = false;
    }
  }
  stageWrap.addEventListener('pointerup', onPointerEnd);
  stageWrap.addEventListener('pointercancel', onPointerEnd);
  stageWrap.addEventListener('wheel', (e) => {
    e.preventDefault();
    const pt = clientToViewport(e.clientX, e.clientY);
    sendInput({ type: 'wheel', x: pt.x, y: pt.y, deltaX: Math.round(e.deltaX), deltaY: Math.round(e.deltaY) });
  }, { passive: false });

  document.getElementById('btnBack').onclick = () => sendInput({ type: 'back' });
  document.getElementById('btnReload').onclick = () => sendInput({ type: 'reload' });
  btnResetZoom.onclick = () => { scale = 1; offX = 0; offY = 0; clampPan(); draw(); };
  btnCaptcha.onclick = zoomCaptcha;
  btnDrag.onclick = () => {
    dragMode = !dragMode;
    btnDrag.textContent = dragMode ? 'Drag' : 'Scroll';
    btnDrag.classList.toggle('active', dragMode);
  };
  btnKbd.onclick = () => {
    const open = kbdBar.classList.toggle('open');
    btnKbd.classList.toggle('active', open);
    if (open) kbdInput.focus();
  };
  btnMask.onclick = () => {
    masked = !masked;
    kbdInput.type = masked ? 'password' : 'text';
  };
  function flushText() {
    const val = kbdInput.value;
    if (!val) return;
    kbdInput.value = '';
    sendInput({ type: 'text', text: val });
  }
  document.getElementById('btnSendText').onclick = flushText;
  document.getElementById('btnBksp').onclick = () => sendInput({ type: 'key', key: 'Backspace' });
  document.getElementById('btnEnter').onclick = () => {
    if (kbdInput.value) flushText();
    sendInput({ type: 'key', key: 'Enter' });
  };
  kbdInput.addEventListener('keydown', (e) => {
    if (e.key === 'Enter') { e.preventDefault(); flushText(); sendInput({ type: 'key', key: 'Enter' }); }
  });
  btnDone.onclick = () => complete('done');
  btnCancel.onclick = () => complete('cancelled');
  window.addEventListener('resize', () => { clampPan(); draw(); });

  function connect() {
    if (terminated) return;
    const url = '/pc/api/browser-handoff/' + encodeURIComponent(ID) + '/stream?ht=' + encodeURIComponent(TOKEN);
    es = new EventSource(url);
    es.onopen = () => {
      elDot.className = 'dot';
      elStatus.textContent = 'Live';
    };
    es.addEventListener('state', (ev) => {
      try { applySession(JSON.parse(ev.data)); } catch (_) {}
    });
    es.addEventListener('frame', (ev) => {
      try {
        const f = JSON.parse(ev.data);
        if (!f || !f.b64) return;
        if (f.device_width && f.device_height) { vpW = f.device_width; vpH = f.device_height; }
        const img = new Image();
        img.onload = () => {
          lastImg = img;
          overlay.classList.add('hidden');
          draw();
        };
        img.src = 'data:image/jpeg;base64,' + f.b64;
      } catch (_) {}
    });
    es.onerror = () => {
      if (terminated) return;
      elDot.className = 'dot warn';
      elStatus.textContent = 'Reconnecting…';
    };
  }

  applySession(session);
  updateTimer();
  connect();
})();
</script>
</body>
</html>
"""
